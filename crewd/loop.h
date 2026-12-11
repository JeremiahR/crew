#pragma once

#include <chrono>
#include <cstdint>
#include <functional>
#include <map>
#include <memory>
#include <vector>

namespace crewd {

// crewd's event loop: file descriptors to watch, and timers, in one thread.
// crewd runs it; a program that hosts a Daemon in its own loop (the window's
// tests) calls runOnce(0) now and then instead.
class Loop {
public:
    using Id = uint64_t;
    using Clock = std::chrono::steady_clock;

    static Loop &instance();

    // Calls `readable` and `writable` when the descriptor is; each can be
    // switched off and on. A hang-up or error counts as readable, or as
    // writable when only that is on.
    Id watch(int fd, std::function<void()> readable, std::function<void()> writable = {});
    void setReadable(Id id, bool on);
    void setWritable(Id id, bool on);
    void unwatch(Id id);

    // Calls `call` once, `ms` from now, unless cancelled first.
    Id after(int ms, std::function<void()> call);
    void cancel(Id id);
    // Calls `call` once the current callback returns.
    void post(std::function<void()> call);

    // Waits up to `ms` (forever for -1) for something to happen, and handles
    // what has.
    void runOnce(int ms);
    // Runs until quit(), and returns its code.
    int run();
    void quit(int code = 0);

private:
    struct Watch {
        int fd = -1;
        bool read = true, write = false;
        std::function<void()> readable, writable;
    };
    struct Timer {
        Clock::time_point due;
        std::function<void()> call;
    };
    Id m_next = 1;
    std::map<Id, Watch> m_watches;
    std::map<Id, Timer> m_timers;
    std::vector<std::function<void()>> m_posted;
    bool m_quit = false;
    int m_code = 0;
};

// A timer on the loop: once, or every interval until stopped. It stops when
// it's destroyed, even from its own callback.
class Timer {
public:
    explicit Timer(std::function<void()> call = {});
    ~Timer();
    Timer(const Timer &) = delete;
    Timer &operator=(const Timer &) = delete;

    void setCallback(std::function<void()> call);
    void setInterval(int ms);
    int interval() const;
    void setSingleShot(bool once);
    void start();
    void start(int ms);
    void stop();
    bool active() const;

private:
    struct State {
        std::function<void()> call;
        int interval = 0;
        bool once = false;
        Loop::Id id = 0;
    };
    static void arm(const std::shared_ptr<State> &state);
    std::shared_ptr<State> m_state;
};

} // namespace crewd
