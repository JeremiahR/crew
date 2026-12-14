#include "value.h"

#include <cmath>
#include <cstdio>
#include <cstring>

namespace crewd {

namespace {

const Value &null() {
    static const Value value;
    return value;
}

const std::string &noString() {
    static const std::string string;
    return string;
}

// CBOR ---------------------------------------------------------------------

void head(std::string &out, int major, uint64_t n) {
    const auto byte = [&](uint64_t b) { out += char(uint8_t(b)); };
    const uint8_t m = uint8_t(major << 5);
    if (n < 24) {
        byte(m | n);
    } else if (n <= 0xff) {
        byte(m | 24);
        byte(n);
    } else if (n <= 0xffff) {
        byte(m | 25);
        for (int s = 8; s >= 0; s -= 8)
            byte(n >> s);
    } else if (n <= 0xffffffffull) {
        byte(m | 26);
        for (int s = 24; s >= 0; s -= 8)
            byte(n >> s);
    } else {
        byte(m | 27);
        for (int s = 56; s >= 0; s -= 8)
            byte(n >> s);
    }
}

void encode(std::string &out, const Value &value) {
    switch (value.type()) {
    case Value::Null:
        out += char(0xf6);
        break;
    case Value::Bool:
        out += char(value.toBool() ? 0xf5 : 0xf4);
        break;
    case Value::Int: {
        const int64_t i = value.toInt();
        if (i >= 0)
            head(out, 0, uint64_t(i));
        else
            head(out, 1, uint64_t(-(i + 1)));
        break;
    }
    case Value::Double: {
        const double d = value.toDouble();
        uint64_t bits;
        std::memcpy(&bits, &d, 8);
        out += char(0xfb);
        for (int s = 56; s >= 0; s -= 8)
            out += char(uint8_t(bits >> s));
        break;
    }
    case Value::String:
    case Value::Bytes:
        head(out, value.type() == Value::String ? 3 : 2, value.toString().size());
        out += value.toString();
        break;
    case Value::Array:
        head(out, 4, value.list().size());
        for (const Value &element : value.list())
            encode(out, element);
        break;
    case Value::Map:
        head(out, 5, value.entries().size());
        for (const auto &[key, element] : value.entries()) {
            head(out, 3, key.size());
            out += key;
            encode(out, element);
        }
        break;
    }
}

struct CborReader {
    const std::string &data;
    size_t pos = 0;
    bool ok = true;
    int depth = 0;

    bool need(size_t n) {
        if (data.size() - pos < n)
            ok = false;
        return ok;
    }
    uint64_t number(int info) {
        if (info < 24)
            return uint64_t(info);
        const size_t n = info == 24 ? 1 : info == 25 ? 2 : info == 26 ? 4 : info == 27 ? 8 : 0;
        if (n == 0 || !need(n)) {
            ok = false;
            return 0;
        }
        uint64_t v = 0;
        for (size_t i = 0; i < n; ++i)
            v = v << 8 | uint8_t(data[pos++]);
        return v;
    }
    static double half(uint16_t h) {
        const int exponent = (h >> 10) & 0x1f, mantissa = h & 0x3ff;
        double v = exponent == 0    ? std::ldexp(mantissa, -24)
                 : exponent == 31   ? (mantissa ? NAN : INFINITY)
                                    : std::ldexp(mantissa + 1024, exponent - 25);
        return (h & 0x8000) ? -v : v;
    }
    Value read() {
        if (!need(1) || ++depth > 64) {
            ok = false;
            return {};
        }
        const uint8_t initial = uint8_t(data[pos++]);
        const int major = initial >> 5, info = initial & 0x1f;
        Value result;
        switch (major) {
        case 0:
            result = Value(int64_t(number(info)));
            break;
        case 1:
            result = Value(-1 - int64_t(number(info)));
            break;
        case 2:
        case 3: {
            const uint64_t n = number(info);
            if (!ok || !need(n))
                break;
            std::string s = data.substr(pos, size_t(n));
            pos += size_t(n);
            result = major == 3 ? Value(std::move(s)) : Value::bytes(std::move(s));
            break;
        }
        case 4: {
            const uint64_t n = number(info);
            Value::List list;
            for (uint64_t i = 0; ok && i < n; ++i)
                list.push_back(read());
            result = Value(std::move(list));
            break;
        }
        case 5: {
            const uint64_t n = number(info);
            Value::Entries entries;
            for (uint64_t i = 0; ok && i < n; ++i) {
                const Value key = read();
                Value element = read();
                // crewd's maps are keyed by text; others are kept as text.
                std::string name = key.type() == Value::Int ? std::to_string(key.toInt()) : key.toString();
                entries.emplace_back(std::move(name), std::move(element));
            }
            result = Value(std::move(entries));
            break;
        }
        case 6:
            // A tag says how to read what follows; crewd reads it as it is.
            number(info);
            result = read();
            break;
        case 7:
            if (info == 20 || info == 21) {
                result = Value(info == 21);
            } else if (info == 22 || info == 23) {
                result = Value();
            } else if (info == 25) {
                result = Value(half(uint16_t(number(info))));
            } else if (info == 26) {
                const uint32_t bits = uint32_t(number(info));
                float f;
                std::memcpy(&f, &bits, 4);
                result = Value(double(f));
            } else if (info == 27) {
                const uint64_t bits = number(info);
                double d;
                std::memcpy(&d, &bits, 8);
                result = Value(d);
            } else if (info < 24) {
                result = Value();
            } else {
                ok = false;
            }
            break;
        }
        --depth;
        return result;
    }
};

// JSON ---------------------------------------------------------------------

void appendUtf8(std::string &out, uint32_t c) {
    if (c < 0x80) {
        out += char(c);
    } else if (c < 0x800) {
        out += char(0xc0 | (c >> 6));
        out += char(0x80 | (c & 0x3f));
    } else if (c < 0x10000) {
        out += char(0xe0 | (c >> 12));
        out += char(0x80 | ((c >> 6) & 0x3f));
        out += char(0x80 | (c & 0x3f));
    } else {
        out += char(0xf0 | (c >> 18));
        out += char(0x80 | ((c >> 12) & 0x3f));
        out += char(0x80 | ((c >> 6) & 0x3f));
        out += char(0x80 | (c & 0x3f));
    }
}

void quote(std::string &out, const std::string &s) {
    out += '"';
    for (const char ch : s) {
        const auto c = uint8_t(ch);
        switch (c) {
        case '"':
            out += "\\\"";
            break;
        case '\\':
            out += "\\\\";
            break;
        case '\n':
            out += "\\n";
            break;
        case '\r':
            out += "\\r";
            break;
        case '\t':
            out += "\\t";
            break;
        case '\b':
            out += "\\b";
            break;
        case '\f':
            out += "\\f";
            break;
        default:
            if (c < 0x20) {
                char escaped[8];
                std::snprintf(escaped, sizeof escaped, "\\u%04x", c);
                out += escaped;
            } else {
                out += ch;
            }
        }
    }
    out += '"';
}

void json(std::string &out, const Value &value, int indent) {
    const bool compact = indent < 0;
    const std::string pad = compact ? std::string() : std::string(size_t(indent + 4), ' ');
    const std::string close = compact ? std::string() : std::string(size_t(indent), ' ');
    switch (value.type()) {
    case Value::Null:
        out += "null";
        break;
    case Value::Bool:
        out += value.toBool() ? "true" : "false";
        break;
    case Value::Int:
        out += std::to_string(value.toInt());
        break;
    case Value::Double: {
        if (!std::isfinite(value.toDouble())) {
            out += "null";
            break;
        }
        char number[32];
        std::snprintf(number, sizeof number, "%.17g", value.toDouble());
        out += number;
        break;
    }
    case Value::String:
    case Value::Bytes:
        quote(out, value.toString());
        break;
    case Value::Array:
        if (value.list().empty()) {
            out += "[]";
            break;
        }
        out += compact ? "[" : "[\n";
        for (size_t i = 0; i < value.list().size(); ++i) {
            out += pad;
            json(out, value.list()[i], compact ? -1 : indent + 4);
            out += i + 1 < value.list().size() ? (compact ? "," : ",\n") : (compact ? "" : "\n");
        }
        out += close + "]";
        break;
    case Value::Map:
        if (value.entries().empty()) {
            out += "{}";
            break;
        }
        out += compact ? "{" : "{\n";
        for (size_t i = 0; i < value.entries().size(); ++i) {
            out += pad;
            quote(out, value.entries()[i].first);
            out += compact ? ":" : ": ";
            json(out, value.entries()[i].second, compact ? -1 : indent + 4);
            out += i + 1 < value.entries().size() ? (compact ? "," : ",\n") : (compact ? "" : "\n");
        }
        out += close + "}";
        break;
    }
}

struct JsonReader {
    const std::string &text;
    size_t pos = 0;
    bool ok = true;
    int depth = 0;

    void space() {
        while (pos < text.size() && (text[pos] == ' ' || text[pos] == '\t' || text[pos] == '\n' || text[pos] == '\r'))
            ++pos;
    }
    bool take(char c) {
        space();
        if (pos < text.size() && text[pos] == c) {
            ++pos;
            return true;
        }
        return false;
    }
    bool word(const char *w) {
        const size_t n = std::strlen(w);
        if (text.compare(pos, n, w) != 0)
            return false;
        pos += n;
        return true;
    }
    int hex4() {
        if (text.size() - pos < 4) {
            ok = false;
            return 0;
        }
        int v = 0;
        for (int i = 0; i < 4; ++i) {
            const char c = text[pos++];
            v <<= 4;
            if (c >= '0' && c <= '9')
                v |= c - '0';
            else if (c >= 'a' && c <= 'f')
                v |= c - 'a' + 10;
            else if (c >= 'A' && c <= 'F')
                v |= c - 'A' + 10;
            else
                ok = false;
        }
        return v;
    }
    std::string string() {
        std::string out;
        ++pos; // the opening quote
        while (ok) {
            if (pos >= text.size()) {
                ok = false;
                break;
            }
            const char c = text[pos++];
            if (c == '"')
                break;
            if (c != '\\') {
                out += c;
                continue;
            }
            if (pos >= text.size()) {
                ok = false;
                break;
            }
            const char e = text[pos++];
            switch (e) {
            case 'n':
                out += '\n';
                break;
            case 't':
                out += '\t';
                break;
            case 'r':
                out += '\r';
                break;
            case 'b':
                out += '\b';
                break;
            case 'f':
                out += '\f';
                break;
            case 'u': {
                uint32_t code = uint32_t(hex4());
                if (code >= 0xd800 && code < 0xdc00 && text.compare(pos, 2, "\\u") == 0) {
                    pos += 2;
                    const uint32_t low = uint32_t(hex4());
                    code = 0x10000 + ((code - 0xd800) << 10) + (low - 0xdc00);
                }
                appendUtf8(out, code);
                break;
            }
            default:
                out += e;
            }
        }
        return out;
    }
    Value read() {
        space();
        if (pos >= text.size() || ++depth > 256) {
            ok = false;
            return {};
        }
        Value result;
        const char c = text[pos];
        if (c == '{') {
            ++pos;
            Value::Entries entries;
            if (!take('}')) {
                do {
                    space();
                    if (pos >= text.size() || text[pos] != '"') {
                        ok = false;
                        break;
                    }
                    std::string key = string();
                    if (!take(':')) {
                        ok = false;
                        break;
                    }
                    entries.emplace_back(std::move(key), read());
                } while (ok && take(','));
                if (ok && !take('}'))
                    ok = false;
            }
            result = Value(std::move(entries));
        } else if (c == '[') {
            ++pos;
            Value::List list;
            if (!take(']')) {
                do
                    list.push_back(read());
                while (ok && take(','));
                if (ok && !take(']'))
                    ok = false;
            }
            result = Value(std::move(list));
        } else if (c == '"') {
            result = Value(string());
        } else if (word("true")) {
            result = Value(true);
        } else if (word("false")) {
            result = Value(false);
        } else if (word("null")) {
            result = Value();
        } else if (c == '-' || (c >= '0' && c <= '9')) {
            const size_t start = pos;
            bool fraction = false;
            ++pos;
            while (pos < text.size()) {
                const char d = text[pos];
                if (d == '.' || d == 'e' || d == 'E' || d == '+' || d == '-')
                    fraction = true;
                else if (d < '0' || d > '9')
                    break;
                ++pos;
            }
            const std::string number = text.substr(start, pos - start);
            if (fraction)
                result = Value(std::strtod(number.c_str(), nullptr));
            else
                result = Value(int64_t(std::strtoll(number.c_str(), nullptr, 10)));
        } else {
            ok = false;
        }
        --depth;
        return result;
    }
};

} // namespace

Value Value::bytes(std::string data) {
    Value value(std::move(data));
    value.m_type = Bytes;
    return value;
}

Value Value::strings(const std::vector<std::string> &list) {
    List values;
    values.reserve(list.size());
    for (const std::string &s : list)
        values.emplace_back(s);
    return Value(std::move(values));
}

int64_t Value::toInt(int64_t fallback) const {
    if (m_type == Int || m_type == Bool)
        return m_int;
    if (m_type == Double && std::isfinite(m_double))
        return int64_t(m_double);
    return fallback;
}

double Value::toDouble(double fallback) const {
    if (m_type == Double)
        return m_double;
    if (m_type == Int)
        return double(m_int);
    return fallback;
}

const std::string &Value::toString() const {
    return (m_type == String || m_type == Bytes) ? m_string : noString();
}

const Value::List &Value::list() const {
    static const List empty;
    return m_type == Array ? m_list : empty;
}

const Value::Entries &Value::entries() const {
    static const Entries empty;
    return m_type == Map ? m_entries : empty;
}

const Value &Value::at(size_t index) const {
    return m_type == Array && index < m_list.size() ? m_list[index] : null();
}

const Value &Value::operator[](const std::string &key) const {
    if (m_type == Map)
        for (const auto &[name, value] : m_entries)
            if (name == key)
                return value;
    return null();
}

bool Value::contains(const std::string &key) const {
    if (m_type == Map)
        for (const auto &entry : m_entries)
            if (entry.first == key)
                return true;
    return false;
}

void Value::append(Value value) {
    if (m_type != Array) {
        *this = Value(List());
    }
    m_list.push_back(std::move(value));
}

void Value::insert(const std::string &key, Value value) {
    if (m_type != Map)
        *this = Value(Entries());
    for (auto &entry : m_entries) {
        if (entry.first == key) {
            entry.second = std::move(value);
            return;
        }
    }
    m_entries.emplace_back(key, std::move(value));
}

std::string Value::toCbor() const {
    std::string out;
    encode(out, *this);
    return out;
}

Value Value::fromCbor(const std::string &data, bool *ok) {
    CborReader reader{data};
    Value value = reader.read();
    const bool good = reader.ok && reader.pos == data.size();
    if (ok)
        *ok = good;
    return good ? value : Value();
}

std::string Value::toJson() const {
    std::string out;
    json(out, *this, 0);
    out += '\n';
    return out;
}

std::string Value::toCompactJson() const {
    std::string out;
    json(out, *this, -1);
    return out;
}

Value Value::fromJson(const std::string &text, bool *ok) {
    JsonReader reader{text};
    Value value = reader.read();
    reader.space();
    const bool good = reader.ok && reader.pos == text.size();
    if (ok)
        *ok = good;
    return good ? value : Value();
}

} // namespace crewd
