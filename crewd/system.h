#pragma once

#include <cstdint>
#include <string>
#include <vector>

// What crewd needs from the system, in POSIX terms that hold on Linux and
// macOS alike.
namespace crewd {

// An environment variable, or empty.
std::string env(const char *name);
std::string homePath();
std::string hostName();
// A random UUID, as text without braces.
std::string newUuid();
// Whether text is a canonical lowercase UUID (8-4-4-4-12 hex).
bool isValidUuid(const std::string &text);

// The path without ".", "..", or repeated and trailing slashes.
std::string cleanPath(const std::string &path);
// Where the path really leads, through links; empty if it doesn't exist.
std::string canonicalPath(const std::string &path);
std::string fileName(const std::string &path);
std::string parentPath(const std::string &path);
bool exists(const std::string &path);
bool isDirectory(const std::string &path);
// When it last changed, in ms since the epoch; -1 if it doesn't exist.
int64_t modifiedMs(const std::string &path);
int64_t fileSize(const std::string &path);
bool makePath(const std::string &path);
// The names in a folder, without "." and "..".
std::vector<std::string> listDirectory(const std::string &path);
bool readFile(const std::string &path, std::string *contents);
// The first line of a file, without its newline.
bool readFirstLine(const std::string &path, std::string *line);
// Writes a new file beside it and moves that over it, so a crash never
// leaves half a file.
bool writeFileAtomically(const std::string &path, const std::string &contents);
// The program's full path, from PATH; empty if there isn't one.
std::string findExecutable(const std::string &name);
// What a command prints, trimmed; empty when it fails.
std::string commandOutput(const std::vector<std::string> &command);

std::string trimmed(const std::string &text);
bool startsWith(const std::string &text, const std::string &prefix);
bool endsWith(const std::string &text, const std::string &suffix);
std::string lowercase(std::string text);
// Quoted for a POSIX shell.
std::string shellQuote(const std::string &text);
void appendUtf8(std::string &out, uint32_t codepoint);

// Now, in ms since the epoch.
int64_t nowMs();
// An ISO 8601 time ("2025-01-02T03:04:05.678Z", or with an offset) in ms
// since the epoch; -1 if it isn't one.
int64_t parseIsoTime(const std::string &text);
// "/yyyy/MM/dd" for the UTC day the time falls on.
std::string utcDayPath(int64_t ms);

} // namespace crewd
