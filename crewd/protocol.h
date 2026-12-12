#pragma once

// What crewd and a Crew window say to each other: CBOR maps, each sent as a
// frame with its length in front (four bytes, big-endian), over any byte
// stream. Locally that's a `crewd --stdio` on this computer; remotely it's
// the same command run by ssh. crewd speaks it in plain C++ (crewd/), the
// window with Qt (src/wire.*); this is what they share.
namespace crewd {

// Bumped whenever a message changes shape. A window and a crewd that differ
// say so instead of misreading each other.
constexpr int protocolVersion = 1;

// Bigger than any screen or snapshot; anything larger is a stream that isn't
// crewd's.
constexpr unsigned frameLimit = 64 * 1024 * 1024;

// crewd's own version, which `crewd --version` prints.
constexpr const char *version = "0.4.0";

} // namespace crewd
