/// crewd's framing: a 4-byte big-endian length, then that many bytes of a
/// CBOR map.
public enum Frame {
    /// Larger frames aren't crewd's: crewd/protocol.h's frameLimit.
    public static let limit = 64 * 1024 * 1024

    public static func encode(_ message: CBOR) -> [UInt8] {
        let body = message.encoded()
        let n = UInt32(body.count)
        return [UInt8(n >> 24), UInt8(n >> 16 & 0xff), UInt8(n >> 8 & 0xff), UInt8(n & 0xff)] + body
    }
}

/// Collects bytes as they come, and gives back the messages they complete.
public struct FrameDecoder {
    public enum Failure: Error, Equatable {
        case tooLarge
        case notAMap
        case garbled(String)
    }

    private var buffer: [UInt8] = []
    private var start = 0

    public init() {}

    public mutating func push(_ bytes: [UInt8]) throws -> [CBOR] {
        buffer.append(contentsOf: bytes)
        var messages: [CBOR] = []
        while buffer.count - start >= 4 {
            let n = Int(buffer[start]) << 24 | Int(buffer[start + 1]) << 16 | Int(buffer[start + 2]) << 8 | Int(buffer[start + 3])
            guard n <= Frame.limit else { throw Failure.tooLarge }
            guard buffer.count - start - 4 >= n else { break }
            let body = Array(buffer[start + 4..<start + 4 + n])
            start += 4 + n
            let value: CBOR
            do {
                value = try CBOR.decode(body)
            } catch let error as CBOR.DecodingError {
                throw Failure.garbled(error.reason)
            }
            guard case .map = value else { throw Failure.notAMap }
            messages.append(value)
        }
        // Drop what's been read, now and then rather than on every frame.
        if start > 0 && (start == buffer.count || start > 1 << 16) {
            buffer.removeFirst(start)
            start = 0
        }
        return messages
    }
}
