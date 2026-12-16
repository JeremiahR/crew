package com.hudack.crew.kit

/**
 * crewd's framing: a 4-byte big-endian length, then that many bytes of a CBOR map.
 */
object Frame {
    /** Larger frames aren't crewd's: crewd/protocol.h's frameLimit. */
    const val LIMIT = 64 * 1024 * 1024

    fun encode(message: CBOR): ByteArray {
        val body = message.encode()
        val n = body.size
        val out = ByteArray(4 + n)
        out[0] = (n ushr 24).toByte()
        out[1] = ((n ushr 16) and 0xff).toByte()
        out[2] = ((n ushr 8) and 0xff).toByte()
        out[3] = (n and 0xff).toByte()
        System.arraycopy(body, 0, out, 4, n)
        return out
    }
}

/** Collects bytes as they come, and gives back the messages they complete. */
class FrameDecoder {
    sealed class Failure(message: String) : Exception(message) {
        data object TooLarge : Failure("frame exceeds limit")
        data object NotAMap : Failure("frame is not a CBOR map")
        data class Garbled(val reason: String) : Failure("garbled CBOR: $reason")
    }

    private var buffer = ByteArray(0)
    private var size = 0
    private var start = 0

    fun push(bytes: ByteArray): List<CBOR> {
        if (bytes.isNotEmpty()) {
            ensureCapacity(size + bytes.size)
            System.arraycopy(bytes, 0, buffer, size, bytes.size)
            size += bytes.size
        }
        val messages = ArrayList<CBOR>()
        while (size - start >= 4) {
            val len = ((buffer[start].toLong() and 0xff) shl 24) or
                ((buffer[start + 1].toLong() and 0xff) shl 16) or
                ((buffer[start + 2].toLong() and 0xff) shl 8) or
                (buffer[start + 3].toLong() and 0xff)
            if (len > Frame.LIMIT.toLong()) throw Failure.TooLarge
            val n = len.toInt()
            if (size - start - 4 < n) break
            val body = buffer.copyOfRange(start + 4, start + 4 + n)
            start += 4 + n
            val value = try {
                CBOR.decode(body)
            } catch (e: CBOR.DecodingException) {
                throw Failure.Garbled(e.reason)
            }
            if (!value.isMap) throw Failure.NotAMap
            messages.add(value)
        }
        // Compact periodically rather than on every frame.
        if (start > 0 && (start == size || start > (1 shl 16))) {
            val remaining = size - start
            if (remaining > 0) {
                System.arraycopy(buffer, start, buffer, 0, remaining)
            }
            size = remaining
            start = 0
        }
        return messages
    }

    private fun ensureCapacity(needed: Int) {
        if (needed <= buffer.size) return
        var next = maxOf(buffer.size * 2, 4096)
        while (next < needed) next *= 2
        buffer = buffer.copyOf(next)
    }
}
