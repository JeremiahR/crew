#include "observer.h"
#include "system.h"

#include <algorithm>

namespace crewd {

static bool singleLine(const std::string &s) {
    return !s.empty() && s.size() <= 400 &&
           std::none_of(s.begin(), s.end(), [](unsigned char c) { return c < 32 || c == 127; });
}

std::string hookSummary(const Value &event, const std::string &kind) {
    if (kind != "permission" && kind != "question")
        return {};
    const auto tool = event["tool_name"].toString();
    const auto &input = event["tool_input"];
    if (kind == "question" || tool == "AskUserQuestion") {
        const auto question = input["questions"].at(0)["question"].toString();
        if (singleLine(question))
            return question;
    }
    if (kind == "permission" && singleLine(tool)) {
        const auto description = input["description"].toString();
        return "Allow " + tool + (singleLine(description) ? ": " + description : "?");
    }
    const auto message = event["message"].toString();
    return singleLine(message) ? message : std::string();
}

void Observer::record(const std::string &event) {
    // Diagnostic history is bounded and deliberately contains no
    // terminal text, questions, commands, responses or credentials.
    if (m_events.size() == 64)
        m_events.pop_front();
    m_events.push_back(Value::map({{"seq", ++m_sequence}, {"at", nowMs()}, {"event", event}, {"source", m_source}, {"kind", m_kind}}));
}

void Observer::transition(const std::string &state, const std::string &kind, const std::string &source) {
    invalidate();
    m_consumed = false;
    m_source = source;
    m_state = state;
    m_kind = kind == "permission" || kind == "question" || kind == "auth" ? kind : "";
    m_since = nowMs();
    record(state.empty() ? "clear" : state);
}

bool Observer::invalidate() {
    bool changed = pending();
    m_id.clear();
    m_labels.clear();
    m_question.clear();
    m_visible.clear();
    m_binary = false;
    return changed;
}

Value Observer::fixture(const std::vector<std::string> &visible) const {
    // Allowlist only layout markers, known generic labels and punctuation.
    // Keep no original words, commands, paths, numbers or IDs.
    Value rows = Value::array();
    for (auto line : visible) {
        std::string prefix;
        if (startsWith(line, "❯ ") || startsWith(line, "› ")) {
            prefix = line.substr(0, 4);
            line = trimmed(line.substr(4));
        } else if (startsWith(line, "> ")) {
            prefix = line.substr(0, 2);
            line = trimmed(line.substr(2));
        }
        if (line.size() >= 3 && line.front() >= '1' && line.front() <= '9' && line.substr(1, 2) == ". ") {
            prefix += line.substr(0, 3);
            line = trimmed(line.substr(3));
        }
        const auto lower = lowercase(line);
        if (lower == "yes" || lower == "no" || lower == "esc to cancel" ||
            lower == "enter to confirm · esc to cancel" || lower == "esc to cancel · tab to amend" ||
            startsWith(lower, "esc to cancel ") || startsWith(lower, "↑/↓ navigate"))
            rows.append(prefix + (startsWith(lower, "esc to cancel ") ? "esc to cancel" : lower));
        else if (endsWith(lower, "? (y/n)") || endsWith(lower, "? [y/n]"))
            rows.append(prefix + "Prompt" + lower.substr(lower.size() - 7));
        else
            rows.append(prefix + (endsWith(line, "?") ? "Prompt?" : "Text"));
    }
    return Value::map({{"name", "Captured layout"}, {"state", m_state}, {"kind", m_kind}, {"lines", rows}});
}

bool Observer::parse(std::vector<std::string> lines) {
    // Only the live tail. An example prompt higher in the viewport or a
    // question mark by itself must not create an actionable request.
    if (lines.empty())
        return false;
    const auto last = lowercase(lines.back());
    if (endsWith(last, "(y/n)") || endsWith(last, "[y/n]")) {
        if (!singleLine(last) || !endsWith(trimmed(last.substr(0, last.size() - 5)), "?"))
            return false;
        m_question = lines.back();
        m_labels = {"Yes", "No"};
        m_binary = true;
        return true;
    }
    const auto isFooter = [](const std::string &line) {
        const auto lower = lowercase(line);
        return lower == "esc to cancel" || startsWith(lower, "esc to cancel ") ||
               startsWith(lower, "esc to cancel ·") || lower == "enter to confirm · esc to cancel" ||
               startsWith(lower, "↑/↓ navigate");
    };
    for (int popped = 0; popped < 2 && !lines.empty() && isFooter(lines.back()); ++popped)
        lines.pop_back();
    int markers = 0;
    while (!lines.empty()) {
        auto row = lines.back();
        size_t markerLen = 0;
        if (startsWith(row, "❯ ") || startsWith(row, "› "))
            markerLen = 4;
        else if (startsWith(row, "> "))
            markerLen = 2;
        const bool selected = markerLen > 0;
        if (selected)
            row = trimmed(row.substr(markerLen));
        if (row.size() < 4 || row[0] < '1' || row[0] > '9' || row.substr(1, 2) != ". ")
            break;
        if (selected)
            ++markers;
        if (!singleLine(row) || (!m_labels.empty() && row.front() + 1 != m_labels.back().front()))
            return false;
        m_labels.push_back(row);
        lines.pop_back();
    }
    if (markers != 1 || m_labels.size() < 2 || m_labels.back()[0] != '1' ||
        lines.empty() || !singleLine(lines.back()) || !endsWith(lines.back(), "?"))
        return false;
    m_question = lines.back();
    std::reverse(m_labels.begin(), m_labels.end());
    for (auto &label : m_labels) {
        label = trimmed(label.substr(3));
        if (label.empty())
            return false;
    }
    return true;
}

bool Observer::observe(const std::vector<std::string> &visible) {
    if (m_consumed || m_state != "blocked" || (m_kind != "permission" && m_kind != "question"))
        return false;
    if (pending() && visible == m_visible)
        return false;
    const bool changed = invalidate();
    if (!parse(visible)) {
        invalidate();
        return changed;
    }
    m_visible = visible;
    m_id = newUuid();
    return true;
}

std::string Observer::take(const std::string &request, const std::string &choice) {
    if (!pending() || request != m_id)
        return {};
    std::string key;
    if (choice == "yes" || choice == "no") {
        if (m_binary)
            key = choice == "yes" ? "y" : "n";
        else
            for (size_t i = 0; i < m_labels.size(); ++i)
                if (lowercase(m_labels[i]) == choice) {
                    if (!key.empty())
                        return {};
                    key = std::to_string(i + 1);
                }
    } else if (!m_binary && choice.size() == 1 && choice[0] >= '1' && size_t(choice[0] - '1') < m_labels.size()) {
        key = choice;
    }
    if (!key.empty()) {
        m_consumed = true;
        invalidate();
    }
    return key;
}

void Observer::submitted(bool success) {
    record(success ? "submitted" : "input_failed");
}

void Observer::tool(const std::string &name) {
    // Record categories only. Tool names can be arbitrary plugin strings.
    if (name == "Bash")
        record("ran_command");
    else if (name == "Edit" || name == "Write" || name == "MultiEdit")
        record("edited");
    else if (name == "Read" || name == "Grep" || name == "Glob")
        record("inspected");
    else
        record("used_tool");
}

Value Observer::snapshot() const {
    Value view = Value::map({{"source", m_source}, {"since", m_since}, {"state", m_state}, {"kind", m_kind}});
    // Enough context for a short briefing without shipping the full log on each update.
    Value recent = Value::array();
    for (size_t i = m_events.size() > 4 ? m_events.size() - 4 : 0; i < m_events.size(); ++i)
        recent.append(m_events[i]);
    view.insert("recent", recent);
    if (pending()) {
        Value options = Value::array();
        for (size_t i = 0; i < m_labels.size(); ++i) {
            std::string choice = m_binary ? lowercase(m_labels[i]) : std::to_string(i + 1);
            options.append(Value::map({{"choice", choice}, {"label", m_labels[i]}}));
        }
        view.insert("request", Value::map({{"id", m_id}, {"question", m_question},
                                           {"source", "screen"}, {"choices", options}}));
    }
    return view;
}

// Restore only prior observations, never a prompt or a live activity state.
void Observer::restoreHistory(const Value &history) {
    for (const auto &entry : history.list()) {
        const auto seq = entry["seq"].toInt();
        if (seq <= m_sequence || seq >= INT64_MAX / 2 || !entry["event"].isString())
            continue;
        if (m_events.size() == 64)
            m_events.pop_front();
        m_sequence = seq;
        m_events.push_back(entry);
    }
}

Value Observer::history() const {
    return Value::array(Value::List(m_events.begin(), m_events.end()));
}

} // namespace crewd
