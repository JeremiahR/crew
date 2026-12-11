# Crew

## Platforms: Linux (Omarchy) and macOS

Crew ships today as an Arch package for Omarchy, but it is going cross-platform:
**macOS and Linux/Omarchy**. Keep that in mind in every change. Don't add new
Linux-only assumptions, and take the chance to remove old ones when you touch
nearby code.

- **Keep platform code in one place.** Put OS-specific code behind
  `#ifdef __APPLE__` / `Q_OS_MACOS` in the few files that need it (e.g. pty
  setup in `terminal.cpp`), not spread across the app. Prefer Qt APIs
  (`QStandardPaths`, `QProcess`, `QFileSystemWatcher`) over POSIX or Linux
  calls when Qt has one.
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
  Linux installs a `.desktop` file and a hicolor icon; macOS will need an app
  bundle (`MACOSX_BUNDLE`, `Info.plist`, `.icns`, `macdeployqt`). Keep
  dependencies (Qt 6, libvterm) to ones available from Homebrew as well as
  Arch.
- **Tests.** New tests should pass on both platforms. CI only runs on Arch
  today, so call out anything you couldn't check on macOS.
