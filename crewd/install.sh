#!/bin/sh
# Installs crewd in ~/.local/bin, on a computer a Crew window reaches over
# ssh. The window sends its crewd bundle, unpacks it in a folder of its own
# there, and runs this from that folder. No root needed.
#
# The bundle holds ready-built crewd binaries (dist/crewd-<system>-<arch>,
# static, made by bin/build-crewd) and crewd's source. One that runs here is
# installed as it is; otherwise crewd is built here, which takes nothing but
# a C and C++ compiler.
#
# It says how it's going in lines the window reads, "crew: <step>", and puts
# what went wrong on stderr. With "replace", it then stops the crewd of
# another version that's running, and its agents, so the next window starts
# the new one.

set -u
here=$(pwd)
trap 'cd / && rm -rf "$here"' EXIT

say() { echo "crew: $*"; }
fail() {
    echo "$1" >&2
    exit "${2:-1}"
}

system=$(uname -s)
machine=$(uname -m)
case "$system" in
Linux) os=linux ;;
Darwin) os=darwin ;;
*) os=$(echo "$system" | tr '[:upper:]' '[:lower:]') ;;
esac
case "$machine" in
x86_64 | amd64) arch=x86_64 ;;
aarch64 | arm64) arch=aarch64 ;;
*) arch=$machine ;;
esac

bin="${HOME:?}/.local/bin"
mkdir -p "$bin" || fail "Couldn't make $bin."

crewd=
ready="dist/crewd-$os-$arch"
if [ -f "$ready" ]; then
    chmod 755 "$ready"
    if "./$ready" --version >/dev/null 2>&1; then
        crewd=$ready
    fi
fi

if [ -z "$crewd" ]; then
    say building
    cc=
    for c in "${CC:-}" cc gcc clang; do
        if [ -n "$c" ] && command -v "$c" >/dev/null 2>&1; then
            cc=$c
            break
        fi
    done
    cxx=
    for c in "${CXX:-}" c++ g++ clang++; do
        if [ -n "$c" ] && command -v "$c" >/dev/null 2>&1; then
            cxx=$c
            break
        fi
    done
    if [ -z "$cc" ] || [ -z "$cxx" ]; then
        say "no-compiler $system $machine"
        exit 3
    fi
    mkdir -p build
    log=build/log
    for source in 3rdparty/libvterm/src/*.c; do
        object="build/$(basename "$source" .c).o"
        "$cc" -O2 -std=c99 -I3rdparty/libvterm/include -c "$source" -o "$object" 2>>"$log" || {
            tail -n 20 "$log" >&2
            fail "Couldn't build libvterm with $cc." 5
        }
    done
    # forkpty is in libutil on Linux, and in the C library elsewhere.
    libs=
    if [ "$os" = linux ]; then
        libs=-lutil
    fi
    # shellcheck disable=SC2086
    "$cxx" -O2 -std=c++17 -I3rdparty/libvterm/include crewd/*.cpp build/*.o -o build/crewd $libs 2>>"$log" || {
        tail -n 20 "$log" >&2
        fail "Couldn't build crewd with $cxx." 5
    }
    crewd=build/crewd
    "./$crewd" --version >/dev/null 2>&1 || fail "The crewd built here doesn't run." 5
fi

say installing
# A new file moved over the old one: a crewd that's running keeps its own.
cp "$crewd" "$bin/crewd.new" && chmod 755 "$bin/crewd.new" && mv -f "$bin/crewd.new" "$bin/crewd" ||
    fail "Couldn't put crewd in $bin."

if [ "${1:-}" = replace ]; then
    "$bin/crewd" --stop >/dev/null 2>&1 || true
fi
say done
