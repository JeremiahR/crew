#include "loop.h"

#include <algorithm>
#include <cerrno>
#include <climits>
#include <poll.h>

namespace crewd {

Loop &Loop::instance() {
    static Loop loop;
    return loop;
}

Loop::Id Loop::watch(int fd, std::function<void()> readable, std::function<void()> writable) {
    const Id id = m_next++;
    Watch watch;
    watch.fd = fd;
    watch.read = bool(readable);
    watch.readable = std::move(readable);
    watch.writable = std::move(writable);
    m_watches.emplace(id, std::move(watch));
    return id;
}

void Loop::setReadable(Id id, bool on) {
    if (auto it = m_watches.find(id); it != m_watches.end())
        it->second.read = on && it->second.readable;
}

void Loop::setWritable(Id id, bool on) {
    if (auto it = m_watches.find(id); it != m_watches.end())
        it->second.write = on && it->second.writable;
}

void Loop::unwatch(Id id) { m_watches.erase(id); }

Loop::Id Loop::after(int ms, std::function<void()> call) {
    const Id id = m_next++;
    m_timers.emplace(id, Timer{Clock::now() + std::chrono::milliseconds(std::max(0, ms)), std::move(call)});
    return id;
}

void Loop::cancel(Id id) { m_timers.erase(id); }

void Loop::post(std::function<void()> call) { m_posted.push_back(std::move(call)); }

void Loop::runOnce(int ms) {
    // What was posted runs first, and the wait is short when more is.
    std::vector<std::function<void()>> posted;
    posted.swap(m_posted);
    for (auto &call : posted)
        call();

    int timeout = m_posted.empty() ? ms : 0;
    const auto now = Clock::now();
    for (const auto &[id, timer] : m_timers) {
        const auto left = std::chrono::ceil<std::chrono::milliseconds>(timer.due - now).count();
        const int wait = int(std::clamp<long long>(left, 0, INT_MAX));
        if (timeout < 0 || wait < timeout)
            timeout = wait;
    }

    std::vector<pollfd> fds;
    std::vector<Id> ids;
    for (const auto &[id, watch] : m_watches) {
        if (!watch.read && !watch.write)
            continue;
        fds.push_back({watch.fd, short((watch.read ? POLLIN : 0) | (watch.write ? POLLOUT : 0)), 0});
        ids.push_back(id);
    }
    const int ready = ::poll(fds.data(), nfds_t(fds.size()), timeout);
    if (ready < 0 && errno != EINTR)
        return;

    for (size_t i = 0; ready > 0 && i < fds.size(); ++i) {
        const short events = fds[i].revents;
        if (!events)
            continue;
        const bool trouble = events & (POLLHUP | POLLERR | POLLNVAL);
        // A callback may have unwatched it, or switched it off, already.
        auto it = m_watches.find(ids[i]);
        if (it != m_watches.end() && it->second.read && ((events & POLLIN) || trouble)) {
            auto call = it->second.readable;
            call();
        }
        it = m_watches.find(ids[i]);
        if (it != m_watches.end() && it->second.write
            && ((events & POLLOUT) || (trouble && !it->second.read))) {
            auto call = it->second.writable;
            call();
        }
    }

    // Timers that are due, in the order they were due.
    const auto then = Clock::now();
    std::vector<std::pair<Clock::time_point, Id>> due;
    for (const auto &[id, timer] : m_timers)
        if (timer.due <= then)
            due.emplace_back(timer.due, id);
    std::sort(due.begin(), due.end());
    for (const auto &entry : due) {
        auto it = m_timers.find(entry.second);
        if (it == m_timers.end())
            continue;
        auto call = std::move(it->second.call);
        m_timers.erase(it);
        call();
    }
}

int Loop::run() {
    m_quit = false;
    while (!m_quit)
        runOnce(-1);
    return m_code;
}

void Loop::quit(int code) {
    m_quit = true;
    m_code = code;
}

Timer::Timer(std::function<void()> call) : m_state(std::make_shared<State>()) { m_state->call = std::move(call); }

Timer::~Timer() { stop(); }

void Timer::setCallback(std::function<void()> call) { m_state->call = std::move(call); }

void Timer::setInterval(int ms) { m_state->interval = ms; }

int Timer::interval() const { return m_state->interval; }

void Timer::setSingleShot(bool once) { m_state->once = once; }

void Timer::start(int ms) {
    m_state->interval = ms;
    start();
}

void Timer::start() {
    stop();
    arm(m_state);
}

void Timer::arm(const std::shared_ptr<State> &state) {
    std::weak_ptr<State> weak = state;
    state->id = Loop::instance().after(state->interval, [weak] {
        auto state = weak.lock();
        if (!state)
            return;
        state->id = 0;
        if (!state->once)
            arm(state);
        // A copy, so the callback can stop, restart or destroy the timer.
        auto call = state->call;
        if (call)
            call();
    });
}

void Timer::stop() {
    if (m_state->id) {
        Loop::instance().cancel(m_state->id);
        m_state->id = 0;
    }
}

bool Timer::active() const { return m_state->id != 0; }

} // namespace crewd
