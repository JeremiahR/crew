import Foundation

/// A CBOR value (RFC 8949): the subset crewd sends and reads, which is all of
/// it but tags (skipped) and non-text map keys (dropped).
public enum CBOR: Equatable, Sendable {
    case int(Int64)
    case double(Double)
    case bool(Bool)
    case text(String)
    case bytes([UInt8])
    case array([CBOR])
    case map([String: CBOR])
    case null

    // MARK: Reading

    /// The value under `key` in a map; null when there's none.
    public subscript(key: String) -> CBOR {
        if case .map(let map) = self { return map[key] ?? .null }
        return .null
    }

    /// The item at `index` of an array; null past its end.
    public subscript(index: Int) -> CBOR {
        if case .array(let items) = self, index >= 0, index < items.count { return items[index] }
        return .null
    }

    public func contains(_ key: String) -> Bool {
        if case .map(let map) = self { return map[key] != nil }
        return false
    }

    public var int: Int64? {
        switch self {
        case .int(let value): return value
        case .double(let value) where value.isFinite: return Int64(exactly: value.rounded(.towardZero))
        default: return nil
        }
    }

    /// The value as an Int, or 0.
    public var intValue: Int { int.map { Int(truncatingIfNeeded: $0) } ?? 0 }

    public var string: String {
        if case .text(let text) = self { return text }
        return ""
    }

    public var bool: Bool {
        switch self {
        case .bool(let value): return value
        case .int(let value): return value != 0
        default: return false
        }
    }

    public var array: [CBOR] {
        if case .array(let items) = self { return items }
        return []
    }

    public var isArray: Bool {
        if case .array = self { return true }
        return false
    }

    public var isNull: Bool { self == .null }

    // MARK: Encoding

    public func encoded() -> [UInt8] {
        var out: [UInt8] = []
        encode(into: &out)
        return out
    }

    private static func head(_ major: UInt8, _ value: UInt64, into out: inout [UInt8]) {
        let m = major << 5
        switch value {
        case 0..<24:
            out.append(m | UInt8(value))
        case 24..<0x100:
            out.append(m | 24)
            out.append(UInt8(value))
        case 0x100..<0x10000:
            out.append(m | 25)
            out.append(contentsOf: [UInt8(value >> 8), UInt8(truncatingIfNeeded: value)])
        case 0x10000..<0x1_0000_0000:
            out.append(m | 26)
            for shift in stride(from: 24, through: 0, by: -8) { out.append(UInt8(truncatingIfNeeded: value >> UInt64(shift))) }
        default:
            out.append(m | 27)
            for shift in stride(from: 56, through: 0, by: -8) { out.append(UInt8(truncatingIfNeeded: value >> UInt64(shift))) }
        }
    }

    public func encode(into out: inout [UInt8]) {
        switch self {
        case .int(let value):
            if value >= 0 {
                CBOR.head(0, UInt64(value), into: &out)
            } else {
                CBOR.head(1, UInt64(-1 - value), into: &out)
            }
        case .double(let value):
            out.append(0xfb)
            let bits = value.bitPattern
            for shift in stride(from: 56, through: 0, by: -8) { out.append(UInt8(truncatingIfNeeded: bits >> UInt64(shift))) }
        case .bool(let value):
            out.append(value ? 0xf5 : 0xf4)
        case .null:
            out.append(0xf6)
        case .text(let text):
            let utf8 = Array(text.utf8)
            CBOR.head(3, UInt64(utf8.count), into: &out)
            out.append(contentsOf: utf8)
        case .bytes(let bytes):
            CBOR.head(2, UInt64(bytes.count), into: &out)
            out.append(contentsOf: bytes)
        case .array(let items):
            CBOR.head(4, UInt64(items.count), into: &out)
            for item in items { item.encode(into: &out) }
        case .map(let map):
            CBOR.head(5, UInt64(map.count), into: &out)
            // Sorted, so the same message is always the same bytes.
            for key in map.keys.sorted() {
                CBOR.text(key).encode(into: &out)
                map[key]!.encode(into: &out)
            }
        }
    }

    // MARK: Decoding

    public struct DecodingError: Error, Equatable {
        public let reason: String
    }

    /// Decodes one value that fills `bytes` exactly.
    public static func decode(_ bytes: [UInt8]) throws -> CBOR {
        var reader = Reader(bytes: bytes)
        let value = try reader.item(depth: 0)
        guard reader.offset == bytes.count else { throw DecodingError(reason: "bytes after the value") }
        return value
    }

    private struct Reader {
        let bytes: [UInt8]
        var offset = 0

        mutating func byte() throws -> UInt8 {
            guard offset < bytes.count else { throw DecodingError(reason: "ends early") }
            defer { offset += 1 }
            return bytes[offset]
        }

        mutating func take(_ count: Int) throws -> ArraySlice<UInt8> {
            guard count >= 0, count <= bytes.count - offset else { throw DecodingError(reason: "ends early") }
            defer { offset += count }
            return bytes[offset..<offset + count]
        }

        mutating func number(_ info: UInt8) throws -> UInt64? {
            switch info {
            case 0..<24: return UInt64(info)
            case 24: return UInt64(try byte())
            case 25, 26, 27:
                let count = 1 << Int(info - 24)
                return try take(count).reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
            case 31: return nil // indefinite length
            default: throw DecodingError(reason: "reserved length")
            }
        }

        mutating func length(_ info: UInt8) throws -> Int? {
            guard let n = try number(info) else { return nil }
            guard n <= UInt64(bytes.count) else { throw DecodingError(reason: "too long") }
            return Int(n)
        }

        func isBreak() -> Bool { offset < bytes.count && bytes[offset] == 0xff }

        mutating func chunks(major: UInt8, info: UInt8) throws -> [UInt8] {
            if let n = try length(info) { return Array(try take(n)) }
            var out: [UInt8] = []
            while !isBreak() {
                let head = try byte()
                guard head >> 5 == major, let n = try length(head & 31) else {
                    throw DecodingError(reason: "bad chunk")
                }
                out.append(contentsOf: try take(n))
            }
            offset += 1
            return out
        }

        mutating func item(depth: Int) throws -> CBOR {
            guard depth < 512 else { throw DecodingError(reason: "nested too deeply") }
            let head = try byte()
            let major = head >> 5, info = head & 31
            switch major {
            case 0:
                guard let n = try number(info), n <= UInt64(Int64.max) else { throw DecodingError(reason: "integer too big") }
                return .int(Int64(n))
            case 1:
                guard let n = try number(info), n <= UInt64(Int64.max) else { throw DecodingError(reason: "integer too big") }
                return .int(-1 - Int64(n))
            case 2:
                return .bytes(try chunks(major: 2, info: info))
            case 3:
                let utf8 = try chunks(major: 3, info: info)
                guard let text = String(bytes: utf8, encoding: .utf8) else { throw DecodingError(reason: "bad UTF-8") }
                return .text(text)
            case 4:
                var items: [CBOR] = []
                if let n = try length(info) {
                    items.reserveCapacity(n)
                    for _ in 0..<n { items.append(try item(depth: depth + 1)) }
                } else {
                    while !isBreak() { items.append(try item(depth: depth + 1)) }
                    offset += 1
                }
                return .array(items)
            case 5:
                var map: [String: CBOR] = [:]
                func pair() throws {
                    let key = try item(depth: depth + 1)
                    let value = try item(depth: depth + 1)
                    if case .text(let k) = key { map[k] = value }
                }
                if let n = try length(info) {
                    for _ in 0..<n { try pair() }
                } else {
                    while !isBreak() { try pair() }
                    offset += 1
                }
                return .map(map)
            case 6:
                _ = try number(info)
                return try item(depth: depth + 1)
            default:
                switch info {
                case 20: return .bool(false)
                case 21: return .bool(true)
                case 22, 23: return .null
                case 25:
                    let bits = try take(2).reduce(UInt16(0)) { $0 << 8 | UInt16($1) }
                    return .double(CBOR.half(bits))
                case 26:
                    let bits = try take(4).reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
                    return .double(Double(Float(bitPattern: bits)))
                case 27:
                    let bits = try take(8).reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
                    return .double(Double(bitPattern: bits))
                default:
                    if info < 24 { return .null }
                    if info == 24 { _ = try byte(); return .null }
                    throw DecodingError(reason: "unexpected break")
                }
            }
        }
    }

    private static func half(_ bits: UInt16) -> Double {
        let sign: Double = bits & 0x8000 != 0 ? -1 : 1
        let exponent = Int(bits >> 10 & 0x1f), fraction = Double(bits & 0x3ff)
        switch exponent {
        case 0: return sign * fraction * pow(2, -24)
        case 31: return fraction == 0 ? sign * .infinity : .nan
        default: return sign * (1 + fraction / 1024) * pow(2, Double(exponent - 15))
        }
    }
}

extension CBOR: ExpressibleByStringLiteral, ExpressibleByIntegerLiteral, ExpressibleByBooleanLiteral,
    ExpressibleByArrayLiteral, ExpressibleByDictionaryLiteral, ExpressibleByFloatLiteral, ExpressibleByNilLiteral
{
    public init(stringLiteral value: String) { self = .text(value) }
    public init(integerLiteral value: Int64) { self = .int(value) }
    public init(booleanLiteral value: Bool) { self = .bool(value) }
    public init(arrayLiteral elements: CBOR...) { self = .array(elements) }
    public init(floatLiteral value: Double) { self = .double(value) }
    public init(nilLiteral: ()) { self = .null }
    public init(dictionaryLiteral elements: (String, CBOR)...) {
        self = .map(Dictionary(elements, uniquingKeysWith: { _, last in last }))
    }
}

public extension CBOR {
    init(_ value: Int) { self = .int(Int64(value)) }
    init(_ value: String) { self = .text(value) }
    init(_ value: Bool) { self = .bool(value) }
}
