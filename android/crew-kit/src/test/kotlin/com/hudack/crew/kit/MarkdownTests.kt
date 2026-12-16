package com.hudack.crew.kit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Mirrors ios/CrewKit/Tests/CrewKitTests/MarkdownTests.swift. */
class MarkdownTests {
    @Test
    fun inlineFormattingAndSnakeCasePreservation() {
        val inlines = MarkdownParser.parseInline(
            "Use **bold**, *italic*, ***both***, ~~old~~, `snake_code` and plain_snake_case."
        )
        assertTrue(inlines.contains(MarkdownInline.Bold(listOf(MarkdownInline.Text("bold")))))
        assertTrue(inlines.contains(MarkdownInline.Italic(listOf(MarkdownInline.Text("italic")))))
        assertTrue(inlines.contains(MarkdownInline.BoldItalic(listOf(MarkdownInline.Text("both")))))
        assertTrue(inlines.contains(MarkdownInline.Strikethrough(listOf(MarkdownInline.Text("old")))))
        assertTrue(inlines.contains(MarkdownInline.Code("snake_code")))
        assertTrue(inlines.contains(MarkdownInline.Text(" and plain_snake_case.")))
    }

    @Test
    fun linksBareUrlsAndUnsafeSchemeRejection() {
        val inlines = MarkdownParser.parseInline(
            "See [Crew](https://github.com/mhudack/crew), [bad](javascript:alert(1)), and https://example.com/a_(b)."
        )
        assertTrue(
            inlines.contains(
                MarkdownInline.Link(listOf(MarkdownInline.Text("Crew")), "https://github.com/mhudack/crew")
            )
        )
        assertTrue(
            inlines.contains(
                MarkdownInline.Link(listOf(MarkdownInline.Text("https://example.com/a_(b)")), "https://example.com/a_(b)")
            )
        )
        assertFalse(inlines.any { it is MarkdownInline.Link && it.url.startsWith("javascript:") })
    }

    @Test
    fun nestedListsHeadingsCodeBlocksQuotesAndTables() {
        val md = """
            ### Summary
            - **Top item**
              - Child with `code`
                - Deep child
            1. First step
            2. Second step

            > Quote with **bold**

            ```bash
            cmake --build build -j8
            ```

            | Agent | State |
            | --- | --- |
            | `Mac!` | **idle** |
        """.trimIndent()

        val blocks = MarkdownParser.parseBlocks(md)
        assertEquals(5, blocks.size)

        val heading = blocks[0] as MarkdownBlock.Heading
        assertEquals(3, heading.level)
        assertEquals(listOf(MarkdownInline.Text("Summary")), heading.inlines)

        val list = blocks[1] as MarkdownBlock.BulletList
        assertEquals(5, list.items.size)
        assertEquals(0, list.items[0].indent)
        assertEquals("\u2022", list.items[0].marker)
        assertEquals(1, list.items[1].indent)
        assertEquals("\u25e6", list.items[1].marker)
        assertEquals(2, list.items[2].indent)
        assertEquals("\u25aa", list.items[2].marker)
        assertTrue(list.items[3].ordered)
        assertEquals("1.", list.items[3].marker)
        assertEquals("2.", list.items[4].marker)

        val quote = blocks[2] as MarkdownBlock.Blockquote
        assertTrue(quote.inlines.contains(MarkdownInline.Bold(listOf(MarkdownInline.Text("bold")))))

        val code = blocks[3] as MarkdownBlock.Code
        assertEquals("bash", code.language)
        assertEquals("cmake --build build -j8", code.code)

        val table = blocks[4] as MarkdownBlock.Table
        assertEquals(2, table.headers.size)
        assertEquals(1, table.rows.size)
        assertEquals(listOf(MarkdownInline.Code("Mac!")), table.rows[0][0])
    }

    @Test
    fun unclosedStreamingCodeFence() {
        val blocks = MarkdownParser.parseBlocks("Working:\n```kotlin\nval x = 1")
        assertEquals(2, blocks.size)
        assertEquals(MarkdownBlock.Code("kotlin", "val x = 1"), blocks[1])
    }
}
