#pragma once

#include <QByteArray>
#include <QString>
#include <QVariantList>

// Finds the tailscale CLI, or an empty string if it isn't installed.
// Tests can set CREW_TAILSCALE to a stand-in command (or empty to disable).
QString tailscaleProgram();

// Parses `tailscale status --json` into the online computer peers that can be
// reached over ssh, sorted by name. Each entry is a map with:
//   name: display label (MagicDNS short name, or HostName)
//   destination: ssh host (MagicDNS name when enabled, else Tailscale IP)
//   os: peer operating system (e.g. "linux", "macOS")
//   ip: peer IPv4 (or first Tailscale IP)
QVariantList parseTailscaleStatus(const QByteArray &json);
