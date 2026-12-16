package com.hudack.crew.kit

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class CodingTests {
    @Test
    fun cborRoundTripsAllTypes() {
        val original = CBOR.map(
            "zero" to CBOR.of(0),
            "pos" to CBOR.of(42),
            "big" to CBOR.of(1_000_000_000_000L),
            "neg" to CBOR.of(-1000),
            "dbl" to CBOR.of(3.14159),
            "yes" to CBOR.of(true),
            "no" to CBOR.of(false),
            "nil" to CBOR.NullValue,
            "text" to CBOR.of("hello 🌍"),
            "bytes" to CBOR.of(byteArrayOf(1, 2, 3, -1)),
            "arr" to CBOR.array(CBOR.of(1), CBOR.of("two"), CBOR.map("k" to CBOR.of(true))),
        )
        val encoded = original.encode()
        val decoded = CBOR.decode(encoded)
        assertEquals(original, decoded)
        assertEquals(42, decoded["pos"].intValue)
        assertEquals(-1000L, decoded["neg"].longOrNull)
        assertEquals("hello 🌍", decoded["text"].stringValue)
        assertTrue(decoded["yes"].boolValue)
        assertFalse(decoded["no"].boolValue)
        assertTrue(decoded["nil"].isNull)
        assertEquals("two", decoded["arr"][1].stringValue)
        assertTrue(decoded["arr"][2]["k"].boolValue)
    }

    @Test
    fun cborDecodesIndefiniteLengthAndSkipsTags() {
        // Tag 1 wrapping indefinite array [1, 2]
        val bytes = byteArrayOf(0xc1.toByte(), 0x9f.toByte(), 0x01, 0x02, 0xff.toByte())
        val decoded = CBOR.decode(bytes)
        assertEquals(CBOR.array(CBOR.of(1), CBOR.of(2)), decoded)
    }

    @Test
    fun cborRejectsMalformedInput() {
        assertThrows(CBOR.DecodingException::class.java) { CBOR.decode(byteArrayOf()) }
        assertThrows(CBOR.DecodingException::class.java) { CBOR.decode(byteArrayOf(0x63, 0x41)) } // truncated text
        assertThrows(CBOR.DecodingException::class.java) { CBOR.decode(byteArrayOf(0x01, 0x02)) } // trailing byte
        assertThrows(CBOR.DecodingException::class.java) {
            CBOR.decode(byteArrayOf(0x62, 0xff.toByte(), 0xfe.toByte())) // bad UTF-8
        }
    }

    @Test
    fun frameDecoderHandlesSplitAndMultipleFrames() {
        val m1 = CBOR.map("t" to CBOR.of("hello"), "v" to CBOR.of(1))
        val m2 = CBOR.map("t" to CBOR.of("bell"), "id" to CBOR.of("a1"))
        val stream = Frame.encode(m1) + Frame.encode(m2)

        val decoder = FrameDecoder()
        val got = ArrayList<CBOR>()
        // Feed 1 byte at a time.
        for (b in stream) {
            got.addAll(decoder.push(byteArrayOf(b)))
        }
        assertEquals(listOf(m1, m2), got)
    }

    @Test
    fun frameDecoderRejectsOversizedAndNonMap() {
        val dec1 = FrameDecoder()
        assertThrows(FrameDecoder.Failure.TooLarge::class.java) {
            dec1.push(byteArrayOf(0x7f, 0x00, 0x00, 0x00))
        }
        val dec2 = FrameDecoder()
        assertThrows(FrameDecoder.Failure.NotAMap::class.java) {
            dec2.push(Frame.encode(CBOR.array(CBOR.of(1))))
        }
    }

    @Test
    fun rowsAndColorsDecodeCorrectly() {
        val fgRgb = (0x12L shl 16) or (0x34L shl 8) or 0x56L
        val bgIdx = (0x01L shl 24) or 196L
        val boldItalic = 1 or (1 shl 3)
        val row = CBOR.array(
            CBOR.array(CBOR.of(boldItalic), CBOR.of(fgRgb), CBOR.of(bgIdx), CBOR.of(1), CBOR.of("Hi")),
            CBOR.array(CBOR.of(0), CBOR.of(0x02L shl 24), CBOR.of(0x04L shl 24), CBOR.of(2), CBOR.of("界")),
            CBOR.array(CBOR.of(0), CBOR.of(0x02L shl 24), CBOR.of(0x04L shl 24), CBOR.of(1), CBOR.of("e\u0301"), CBOR.of(true)),
        )
        val cells = Rows.decode(row, columns = 8)
        assertEquals(8, cells.size)
        assertEquals("H", cells[0].text)
        assertTrue(cells[0].attributes.bold)
        assertTrue(cells[0].attributes.italic)
        assertEquals(TermColor.Rgb(0x12, 0x34, 0x56), cells[0].foreground)
        assertEquals(TermColor.Indexed(196), cells[0].background)
        assertEquals("界", cells[2].text)
        assertEquals(2, cells[2].width)
        assertTrue(cells[3].isContinuation)
        assertEquals("e\u0301", cells[4].text)
        assertEquals("Hi界e\u0301", Rows.text(cells))
        assertEquals(Triple(255, 0, 0), TermColor.xterm(196))
        assertEquals(Triple(238, 238, 238), TermColor.xterm(255))
    }

    @Test
    fun screenAppliesSnapshotAndUpdateAndDetectsMismatch() {
        val screen = Screen()
        fun run(text: String) = CBOR.array(
            CBOR.array(CBOR.of(0), CBOR.of(0x02L shl 24), CBOR.of(0x04L shl 24), CBOR.of(1), CBOR.of(text))
        )
        screen.applySnapshot(
            CBOR.map(
                "size" to CBOR.array(CBOR.of(2), CBOR.of(10)),
                "sb" to CBOR.array(run("old")),
                "rows" to CBOR.array(run("line 0"), run("line 1")),
                "cur" to CBOR.array(CBOR.of(1), CBOR.of(6), CBOR.of(true)),
                "alt" to CBOR.of(false),
                "mouse" to CBOR.of(0),
            )
        )
        assertTrue(screen.hasContent)
        assertEquals(3, screen.lineCount)
        assertEquals("old\nline 0\nline 1", screen.text)
        assertEquals(1, screen.cursorRow)
        assertEquals(6, screen.cursorColumn)

        val ok = screen.applyUpdate(
            CBOR.map(
                "lines" to CBOR.array(run("pushed")),
                "rows" to CBOR.array(CBOR.array(CBOR.of(1), run("updated"))),
                "cur" to CBOR.array(CBOR.of(1), CBOR.of(7), CBOR.of(true)),
                "sb" to CBOR.of(2),
            )
        )
        assertTrue(ok)
        assertEquals("old\npushed\nline 0\nupdated", screen.text)

        val mismatch = screen.applyUpdate(
            CBOR.map(
                "cur" to CBOR.array(CBOR.of(1), CBOR.of(7), CBOR.of(true)),
                "sb" to CBOR.of(99),
            )
        )
        assertFalse(mismatch)
    }

    @Test
    fun protocolConstantsMatchCrewdHeader() {
        // Verify crew-kit stays in sync with crewd/protocol.h.
        val header = findRepoRoot().resolve("crewd/protocol.h").readText()
        assertTrue(header.contains("protocolVersion = $PROTOCOL_VERSION;"))
        assertTrue(header.contains("frameLimit = 64 * 1024 * 1024;"))
        assertEquals(64 * 1024 * 1024, Frame.LIMIT)
    }

    companion object {
        fun findRepoRoot(): File {
            var dir = File(System.getProperty("user.dir")).canonicalFile
            repeat(6) {
                if (File(dir, "crewd/protocol.h").isFile && File(dir, "share/voice/cases.json").isFile) {
                    return dir
                }
                dir = dir.parentFile ?: return@repeat
            }
            error("Could not locate crew repository root from ${System.getProperty("user.dir")}")
        }
    }
}
