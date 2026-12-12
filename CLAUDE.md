# Crew

## Platforms: Linux (Omarchy) and macOS

Crew ships today as an Arch package for Omarchy, but it is going cross-platform:
**macOS and Linux/Omarchy**. Keep that in mind in every change. Don't add new
Linux-only assumptions, and take the chance to remove old ones when you touch
nearby code.

- **Keep platform code in one place.** Put OS-specific code behind
  `#ifdef __APPLE__` / `Q_OS_MACOS` in the few files that need it (e.g. pty
  setup in `crewd/terminal.cpp`), not spread across the app. In the window
  (`src/`), prefer Qt APIs (`QStandardPaths`, `QProcess`,
  `QFileSystemWatcher`) over POSIX or Linux calls when Qt has one.
- **crewd is plain C++.** `crewd/` uses POSIX and libvterm and nothing
  else, so it builds as one static binary for any Linux and as a macOS one
  (`bin/build-crewd`), and with only a compiler on a server. Don't add Qt or
  any other library to it; the window shares only `crewd/protocol.h`, and
  talks to it through the wire format.
- **No Linux-only APIs.** That means no `/proc`, inotify, epoll, `prctl`, or
  `<pty.h>` (macOS has `forkpty` in `<util.h>`). If one can't be avoided, wrap
  it and give macOS its own path.
- **Omarchy and Hyprland are optional.** Theme, language, rounding and
  `omarchy-*` / `hyprctl` integrations must fall back to sensible defaults
  when they aren't there, as `theme.cpp` and `translator.cpp` already do. Never
  make one a hard requirement.
- **Modifier keys.** On macOS, Qt reports Cmd as `Qt::ControlModifier` and
  the real Ctrl key as `Qt::MetaModifier`. Terminal input must send control
  codes for the real Ctrl key, and app shortcuts should use Cmd on macOS. Think
  about both platforms whenever you add or change a key binding.
- **Shell and environment.** Don't assume bash, `SHELL` being set, or XDG
  paths. macOS defaults to zsh, and apps opened from Finder get a minimal
  environment.
- **Build and packaging.** Keep `CMakeLists.txt` building on both platforms.
  Linux installs a `.desktop` file and a hicolor icon; macOS builds
  `Crew.app` (`MACOSX_BUNDLE`, `share/Info.plist.in`, `share/crew.icns`,
  crewd copied into `Contents/MacOS`), and `bin/package-macos` runs
  `macdeployqt` on it. CI builds, tests and packages it on macOS too. Keep
  dependencies (Qt 6) to ones available from Homebrew as well as Arch;
  libvterm is vendored in `3rdparty/libvterm`.
- **Tests.** New tests should pass on both platforms. CI only runs on Arch
  today, so call out anything you couldn't check on macOS.
