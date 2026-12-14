#pragma once

#include <cstdint>
#include <string>
#include <type_traits>
#include <utility>
#include <vector>

namespace crewd {

// A CBOR or JSON value: what crewd says to windows, and what it keeps in its
// state file. Maps keep their keys in the order they were added.
class Value {
public:
    enum Type { Null, Bool, Int, Double, String, Bytes, Array, Map };
    using List = std::vector<Value>;
    using Entries = std::vector<std::pair<std::string, Value>>;

    Value() = default;
    Value(std::nullptr_t) {}
    Value(bool b) : m_type(Bool), m_int(b) {}
    template <typename T, std::enable_if_t<std::is_integral_v<T> && !std::is_same_v<T, bool>, int> = 0>
    Value(T i) : m_type(Int), m_int(int64_t(i)) {}
    Value(double d) : m_type(Double), m_double(d) {}
    Value(const char *s) : m_type(String), m_string(s) {}
    Value(std::string s) : m_type(String), m_string(std::move(s)) {}
    Value(List list) : m_type(Array), m_list(std::move(list)) {}
    Value(Entries entries) : m_type(Map), m_entries(std::move(entries)) {}

    static Value bytes(std::string data);
    static Value array(List list = {}) { return Value(std::move(list)); }
    static Value map(Entries entries = {}) { return Value(std::move(entries)); }
    static Value strings(const std::vector<std::string> &list);

    Type type() const { return m_type; }
    bool isNull() const { return m_type == Null; }
    bool isString() const { return m_type == String; }
    bool isArray() const { return m_type == Array; }
    bool isMap() const { return m_type == Map; }

    bool toBool() const { return (m_type == Bool || m_type == Int) ? m_int != 0 : false; }
    int64_t toInt(int64_t fallback = 0) const;
    double toDouble(double fallback = 0) const;
    // A string's text, or a byte string's bytes; empty for anything else.
    const std::string &toString() const;

    // An array's elements, or a map's entries; empty for anything else.
    const List &list() const;
    const Entries &entries() const;
    size_t size() const { return m_type == Array ? m_list.size() : m_type == Map ? m_entries.size() : 0; }
    // An array's element, or null.
    const Value &at(size_t index) const;
    // A map's value for the key, or null.
    const Value &operator[](const std::string &key) const;
    bool contains(const std::string &key) const;

    // Makes this an array or a map, if it isn't one, and adds to it. insert
    // replaces the value of a key that's already there.
    void append(Value value);
    void insert(const std::string &key, Value value);

    // CBOR, as a window reads it.
    std::string toCbor() const;
    // A value from CBOR; `ok` is false when it isn't valid, or is followed by
    // more than the one value.
    static Value fromCbor(const std::string &data, bool *ok = nullptr);

    // JSON, indented for people to read, or compact single-line for NDJSON streams.
    std::string toJson() const;
    std::string toCompactJson() const;
    static Value fromJson(const std::string &text, bool *ok = nullptr);

private:
    Type m_type = Null;
    int64_t m_int = 0;
    double m_double = 0;
    std::string m_string;
    List m_list;
    Entries m_entries;
};

} // namespace crewd
