package com.hudack.crew.kit

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.math.pow
import kotlin.math.truncate

/**
 * A CBOR value (RFC 8949): the subset crewd sends and reads, which is all of it
 * except tags (skipped) and non-text map keys (dropped).
 */
sealed class CBOR {
    data class IntValue(val value: Long) : CBOR()
    data class DoubleValue(val value: Double) : CBOR()
    data class BoolValue(val value: Boolean) : CBOR()
    data class TextValue(val value: String) : CBOR()
    class BytesValue(val value: ByteArray) : CBOR() {
        override fun equals(other: Any?): Boolean =
            this === other || (other is BytesValue && value.contentEquals(other.value))

        override fun hashCode(): Int = value.contentHashCode()
        override fun toString(): String = "BytesValue(${value.size} bytes)"
    }

    data class ArrayValue(val items: List<CBOR>) : CBOR()
    data class MapValue(val entries: Map<String, CBOR>) : CBOR()
    data object NullValue : CBOR()

    // Reading helpers

    operator fun get(key: String): CBOR = (this as? MapValue)?.entries?.get(key) ?: NullValue

    operator fun get(index: Int): CBOR {
        val items = (this as? ArrayValue)?.items ?: return NullValue
        return if (index in items.indices) items[index] else NullValue
    }

    fun containsKey(key: String): Boolean = (this as? MapValue)?.entries?.containsKey(key) == true

    val longOrNull: Long?
        get() = when (this) {
            is IntValue -> value
            is DoubleValue -> if (value.isFinite()) truncate(value).toLong() else null
            else -> null
        }

    val intValue: Int get() = longOrNull?.toInt() ?: 0

    val stringValue: String get() = (this as? TextValue)?.value ?: ""

    val boolValue: Boolean
        get() = when (this) {
            is BoolValue -> value
            is IntValue -> value != 0L
            else -> false
        }

    val arrayValue: List<CBOR> get() = (this as? ArrayValue)?.items ?: emptyList()

    val mapValue: Map<String, CBOR>? get() = (this as? MapValue)?.entries

    val isArray: Boolean get() = this is ArrayValue
    val isMap: Boolean get() = this is MapValue
    val isNull: Boolean get() = this === NullValue

    fun toJsonElement(): JsonElement = when (this) {
        is IntValue -> JsonPrimitive(value)
        is DoubleValue -> if (value.isFinite()) JsonPrimitive(value) else JsonNull
        is BoolValue -> JsonPrimitive(value)
        is TextValue -> JsonPrimitive(value)
        is BytesValue -> JsonPrimitive(Base64.getEncoder().encodeToString(value))
        is ArrayValue -> JsonArray(items.map { it.toJsonElement() })
        is MapValue -> JsonObject(entries.mapValues { it.value.toJsonElement() })
        NullValue -> JsonNull
    }

    // Encoding

    fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        encodeInto(out)
        return out.toByteArray()
    }

    fun encodeInto(out: ByteArrayOutputStream) {
        when (this) {
            is IntValue -> {
                if (value >= 0) {
                    writeHead(0, value.toULong(), out)
                } else {
                    writeHead(1, (-1L - value).toULong(), out)
                }
            }
            is DoubleValue -> {
                out.write(0xfb)
                val bits = value.toBits()
                for (shift in 56 downTo 0 step 8) {
                    out.write(((bits ushr shift) and 0xff).toInt())
                }
            }
            is BoolValue -> out.write(if (value) 0xf5 else 0xf4)
            NullValue -> out.write(0xf6)
            is TextValue -> {
                val utf8 = value.toByteArray(StandardCharsets.UTF_8)
                writeHead(3, utf8.size.toULong(), out)
                out.write(utf8)
            }
            is BytesValue -> {
                writeHead(2, value.size.toULong(), out)
                out.write(value)
            }
            is ArrayValue -> {
                writeHead(4, items.size.toULong(), out)
                for (item in items) item.encodeInto(out)
            }
            is MapValue -> {
                writeHead(5, entries.size.toULong(), out)
                // Sorted so the same message always produces identical bytes.
                for (key in entries.keys.sorted()) {
                    TextValue(key).encodeInto(out)
                    entries.getValue(key).encodeInto(out)
                }
            }
        }
    }

    class DecodingException(val reason: String) : Exception(reason)

    companion object {
        fun of(value: Int): CBOR = IntValue(value.toLong())
        fun of(value: Long): CBOR = IntValue(value)
        fun of(value: Double): CBOR = DoubleValue(value)
        fun of(value: Boolean): CBOR = BoolValue(value)
        fun of(value: String): CBOR = TextValue(value)
        fun of(value: ByteArray): CBOR = BytesValue(value)
        fun array(vararg items: CBOR): CBOR = ArrayValue(items.toList())
        fun array(items: List<CBOR>): CBOR = ArrayValue(items)
        fun map(vararg pairs: Pair<String, CBOR>): CBOR = MapValue(linkedMapOf(*pairs))
        fun map(entries: Map<String, CBOR>): CBOR = MapValue(entries)

        fun fromJsonElement(el: JsonElement): CBOR = when (el) {
            is JsonNull -> NullValue
            is JsonPrimitive -> when {
                el.isString -> TextValue(el.content)
                el.booleanOrNull != null -> BoolValue(el.booleanOrNull!!)
                el.longOrNull != null -> IntValue(el.longOrNull!!)
                el.doubleOrNull != null -> {
                    val d = el.doubleOrNull!!
                    if (d.isFinite() && d == truncate(d) && kotlin.math.abs(d) < 1e15) {
                        IntValue(d.toLong())
                    } else {
                        DoubleValue(d)
                    }
                }
                else -> TextValue(el.content)
            }
            is JsonArray -> ArrayValue(el.map(::fromJsonElement))
            is JsonObject -> MapValue(el.mapValues { fromJsonElement(it.value) })
        }

        private fun writeHead(major: Int, value: ULong, out: ByteArrayOutputStream) {
            val m = major shl 5
            when {
                value < 24u -> out.write(m or value.toInt())
                value < 0x100u -> {
                    out.write(m or 24)
                    out.write(value.toInt())
                }
                value < 0x10000u -> {
                    out.write(m or 25)
                    out.write((value shr 8).toInt() and 0xff)
                    out.write(value.toInt() and 0xff)
                }
                value < 0x1_0000_0000u -> {
                    out.write(m or 26)
                    for (shift in 24 downTo 0 step 8) {
                        out.write((value shr shift).toInt() and 0xff)
                    }
                }
                else -> {
                    out.write(m or 27)
                    for (shift in 56 downTo 0 step 8) {
                        out.write((value shr shift).toInt() and 0xff)
                    }
                }
            }
        }

        /** Decodes one value that fills [bytes] exactly. */
        fun decode(bytes: ByteArray): CBOR {
            val reader = Reader(bytes)
            val value = reader.item(0)
            if (reader.offset != bytes.size) {
                throw DecodingException("bytes after the value")
            }
            return value
        }

        private fun decodeHalf(bits: Int): Double {
            val sign = if ((bits and 0x8000) != 0) -1.0 else 1.0
            val exponent = (bits ushr 10) and 0x1f
            val fraction = (bits and 0x3ff).toDouble()
            return when (exponent) {
                0 -> sign * fraction * 2.0.pow(-24)
                31 -> if (fraction == 0.0) sign * Double.POSITIVE_INFINITY else Double.NaN
                else -> sign * (1.0 + fraction / 1024.0) * 2.0.pow(exponent - 15)
            }
        }
    }

    private class Reader(private val bytes: ByteArray) {
        var offset = 0

        private fun readByte(): Int {
            if (offset >= bytes.size) throw DecodingException("ends early")
            return bytes[offset++].toInt() and 0xff
        }

        private fun take(count: Int): ByteArray {
            if (count < 0 || count > bytes.size - offset) throw DecodingException("ends early")
            val slice = bytes.copyOfRange(offset, offset + count)
            offset += count
            return slice
        }

        private fun number(info: Int): ULong? = when (info) {
            in 0 until 24 -> info.toULong()
            24 -> readByte().toULong()
            25, 26, 27 -> {
                val count = 1 shl (info - 24)
                var acc = 0uL
                for (b in take(count)) {
                    acc = (acc shl 8) or (b.toInt() and 0xff).toULong()
                }
                acc
            }
            31 -> null // indefinite length
            else -> throw DecodingException("reserved length")
        }

        private fun length(info: Int): Int? {
            val n = number(info) ?: return null
            if (n > bytes.size.toULong()) throw DecodingException("too long")
            return n.toInt()
        }

        private fun isBreak(): Boolean = offset < bytes.size && (bytes[offset].toInt() and 0xff) == 0xff

        private fun chunks(major: Int, info: Int): ByteArray {
            val len = length(info)
            if (len != null) return take(len)
            val out = ByteArrayOutputStream()
            while (!isBreak()) {
                val head = readByte()
                val chunkLen = length(head and 31)
                if ((head ushr 5) != major || chunkLen == null) {
                    throw DecodingException("bad chunk")
                }
                out.write(take(chunkLen))
            }
            offset += 1
            return out.toByteArray()
        }

        fun item(depth: Int): CBOR {
            if (depth >= 512) throw DecodingException("nested too deeply")
            val head = readByte()
            val major = head ushr 5
            val info = head and 31
            return when (major) {
                0 -> {
                    val n = number(info)
                    if (n == null || n > Long.MAX_VALUE.toULong()) throw DecodingException("integer too big")
                    IntValue(n.toLong())
                }
                1 -> {
                    val n = number(info)
                    if (n == null || n > Long.MAX_VALUE.toULong()) throw DecodingException("integer too big")
                    IntValue(-1L - n.toLong())
                }
                2 -> BytesValue(chunks(2, info))
                3 -> {
                    val utf8 = chunks(3, info)
                    val decoder = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                    val text = try {
                        decoder.decode(ByteBuffer.wrap(utf8)).toString()
                    } catch (_: CharacterCodingException) {
                        throw DecodingException("bad UTF-8")
                    }
                    TextValue(text)
                }
                4 -> {
                    val len = length(info)
                    val items = if (len != null) {
                        ArrayList<CBOR>(len).also { list ->
                            repeat(len) { list.add(item(depth + 1)) }
                        }
                    } else {
                        val list = ArrayList<CBOR>()
                        while (!isBreak()) list.add(item(depth + 1))
                        offset += 1
                        list
                    }
                    ArrayValue(items)
                }
                5 -> {
                    val map = LinkedHashMap<String, CBOR>()
                    fun readPair() {
                        val key = item(depth + 1)
                        val value = item(depth + 1)
                        if (key is TextValue) map[key.value] = value
                    }
                    val len = length(info)
                    if (len != null) {
                        repeat(len) { readPair() }
                    } else {
                        while (!isBreak()) readPair()
                        offset += 1
                    }
                    MapValue(map)
                }
                6 -> {
                    number(info)
                    item(depth + 1)
                }
                else -> when (info) {
                    20 -> BoolValue(false)
                    21 -> BoolValue(true)
                    22, 23 -> NullValue
                    25 -> {
                        val b = take(2)
                        val bits = ((b[0].toInt() and 0xff) shl 8) or (b[1].toInt() and 0xff)
                        DoubleValue(decodeHalf(bits))
                    }
                    26 -> {
                        val b = take(4)
                        val bits = ((b[0].toInt() and 0xff) shl 24) or
                            ((b[1].toInt() and 0xff) shl 16) or
                            ((b[2].toInt() and 0xff) shl 8) or
                            (b[3].toInt() and 0xff)
                        DoubleValue(Float.fromBits(bits).toDouble())
                    }
                    27 -> {
                        val b = take(8)
                        var bits = 0L
                        for (byte in b) {
                            bits = (bits shl 8) or (byte.toLong() and 0xff)
                        }
                        DoubleValue(Double.fromBits(bits))
                    }
                    else -> when {
                        info < 24 -> NullValue
                        info == 24 -> {
                            readByte()
                            NullValue
                        }
                        else -> throw DecodingException("unexpected break")
                    }
                }
            }
        }
    }
}
