package com.hudack.crew.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hudack.crew.CrewGreen
import com.hudack.crew.kit.MarkdownBlock
import com.hudack.crew.kit.MarkdownInline
import com.hudack.crew.kit.MarkdownParser
import kotlinx.coroutines.delay

/**
 * Renders Markdown blocks (headings, paragraphs, nested lists, fenced code blocks with Copy,
 * blockquotes, tables, horizontal rules) or inline-only Markdown using [MarkdownParser].
 * Matches `ios/Crew/Views/MarkdownView.swift`.
 */
@Composable
fun MarkdownView(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    color: Color = Color.Unspecified,
    inlineOnly: Boolean = false,
    maxLines: Int = Int.MAX_VALUE,
) {
    val accent = MaterialTheme.colorScheme.primary
    val codeBg = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    if (inlineOnly) {
        val annotated = remember(text, accent, codeBg) {
            buildMarkdownAnnotatedString(MarkdownParser.parseInline(text), accent, codeBg)
        }
        Text(
            text = annotated,
            style = style,
            color = color,
            maxLines = maxLines,
            overflow = if (maxLines < Int.MAX_VALUE) TextOverflow.Ellipsis else TextOverflow.Clip,
            modifier = modifier,
        )
        return
    }

    val blocks = remember(text) { MarkdownParser.parseBlocks(text) }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (block in blocks) {
            MarkdownBlockView(block = block, baseStyle = style, color = color, accent = accent, codeBg = codeBg)
        }
    }
}

@Composable
private fun MarkdownBlockView(
    block: MarkdownBlock,
    baseStyle: TextStyle,
    color: Color,
    accent: Color,
    codeBg: Color,
) {
    when (block) {
        is MarkdownBlock.Paragraph -> {
            val annotated = remember(block.inlines, accent, codeBg) {
                buildMarkdownAnnotatedString(block.inlines, accent, codeBg)
            }
            SelectionContainer {
                Text(text = annotated, style = baseStyle, color = color)
            }
        }

        is MarkdownBlock.Heading -> {
            val annotated = remember(block.inlines, accent, codeBg) {
                buildMarkdownAnnotatedString(block.inlines, accent, codeBg)
            }
            val headingStyle = when (block.level) {
                1 -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                2 -> MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                else -> MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
            }
            Text(
                text = annotated,
                style = headingStyle,
                color = color,
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        is MarkdownBlock.BulletList -> {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (item in block.items) {
                    val annotated = remember(item.inlines, accent, codeBg) {
                        buildMarkdownAnnotatedString(item.inlines, accent, codeBg)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = (item.indent * 16).dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            text = item.marker,
                            style = if (item.ordered) {
                                MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Medium,
                                )
                            } else {
                                baseStyle
                            },
                            color = when {
                                item.ordered -> MaterialTheme.colorScheme.onSurfaceVariant
                                item.indent == 0 -> accent
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.width(if (item.ordered) 22.dp else 12.dp),
                        )
                        SelectionContainer(modifier = Modifier.weight(1f)) {
                            Text(text = annotated, style = baseStyle, color = color)
                        }
                    }
                }
            }
        }

        is MarkdownBlock.Code -> {
            CodeBlockView(language = block.language, code = block.code)
        }

        is MarkdownBlock.Blockquote -> {
            val annotated = remember(block.inlines, accent, codeBg) {
                buildMarkdownAnnotatedString(block.inlines, accent, codeBg)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(1.5.dp))
                        .background(accent.copy(alpha = 0.65f)),
                )
                Text(
                    text = annotated,
                    style = baseStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        is MarkdownBlock.Table -> {
            Surface(
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                color = Color.Transparent,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (cell in block.headers) {
                            val annotated = remember(cell, accent, codeBg) {
                                buildMarkdownAnnotatedString(cell, accent, codeBg)
                            }
                            Text(
                                text = annotated,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    HorizontalDivider()
                    block.rows.forEachIndexed { rowIdx, row ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for (cell in row) {
                                val annotated = remember(cell, accent, codeBg) {
                                    buildMarkdownAnnotatedString(cell, accent, codeBg)
                                }
                                Text(
                                    text = annotated,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        if (rowIdx + 1 < block.rows.size) {
                            HorizontalDivider()
                        }
                    }
                }
            }
        }

        MarkdownBlock.Rule -> HorizontalDivider()
    }
}

@Composable
private fun CodeBlockView(language: String, code: String) {
    val context = LocalContext.current
    var copied by remember(code) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_500L)
            copied = false
        }
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = language.ifEmpty { "code" },
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("code", code))
                            copied = true
                        }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                        contentDescription = if (copied) "Copied" else "Copy",
                        tint = if (copied) CrewGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = if (copied) "Copied" else "Copy",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = if (copied) CrewGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            HorizontalDivider()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(10.dp),
            ) {
                SelectionContainer {
                    Text(
                        text = code,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 18.sp,
                        ),
                    )
                }
            }
        }
    }
}

private fun buildMarkdownAnnotatedString(
    inlines: List<MarkdownInline>,
    accent: Color,
    codeBg: Color,
): AnnotatedString = buildAnnotatedString {
    fun appendNode(
        node: MarkdownInline,
        bold: Boolean,
        italic: Boolean,
        strike: Boolean,
        linkUrl: String?,
    ) {
        when (node) {
            is MarkdownInline.Text -> {
                val style = SpanStyle(
                    fontWeight = if (bold) FontWeight.Bold else null,
                    fontStyle = if (italic) FontStyle.Italic else null,
                    textDecoration = when {
                        strike && linkUrl != null -> TextDecoration.combine(listOf(TextDecoration.LineThrough, TextDecoration.Underline))
                        strike -> TextDecoration.LineThrough
                        linkUrl != null -> TextDecoration.Underline
                        else -> null
                    },
                    color = if (linkUrl != null) accent else Color.Unspecified,
                )
                val start = length
                append(node.value)
                addStyle(style, start, length)
            }
            MarkdownInline.LineBreak -> append("\n")
            is MarkdownInline.Bold -> node.children.forEach { appendNode(it, true, italic, strike, linkUrl) }
            is MarkdownInline.Italic -> node.children.forEach { appendNode(it, bold, true, strike, linkUrl) }
            is MarkdownInline.BoldItalic -> node.children.forEach { appendNode(it, true, true, strike, linkUrl) }
            is MarkdownInline.Strikethrough -> node.children.forEach { appendNode(it, bold, italic, true, linkUrl) }
            is MarkdownInline.Code -> {
                val start = length
                append(" ${node.code} ")
                addStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = codeBg,
                        textDecoration = if (linkUrl != null) TextDecoration.Underline else null,
                    ),
                    start,
                    length,
                )
            }
            is MarkdownInline.Link -> {
                val start = length
                node.label.forEach { appendNode(it, bold, italic, strike, node.url) }
                addLink(
                    LinkAnnotation.Url(
                        url = node.url,
                        styles = TextLinkStyles(
                            style = SpanStyle(
                                color = accent,
                                textDecoration = TextDecoration.Underline,
                            )
                        ),
                    ),
                    start,
                    length,
                )
            }
        }
    }
    inlines.forEach { appendNode(it, bold = false, italic = false, strike = false, linkUrl = null) }
}
