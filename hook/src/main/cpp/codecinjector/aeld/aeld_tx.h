#pragma once
#include <atomic>

namespace aeld {
// Only the timer worker owns PCM, packet and encoder state. The BT stack may
// announce a suspend or post a feeding_flush from another thread. A failed
// suspend can reopen TX, but cannot cancel an actual feeding_flush.
class TxBoundary {
public:
    void suspend(bool value) {
        if (value) state_.fetch_or(kSuspend, std::memory_order_release);
        else state_.fetch_and(~kSuspend, std::memory_order_release);
    }
    void flush() { state_.fetch_or(kFlush, std::memory_order_release); }
    bool take_flush() {
        if (!(state_.load(std::memory_order_acquire) & kFlush)) return false;
        return (state_.fetch_and(~kFlush, std::memory_order_acq_rel) & kFlush) != 0;
    }
    bool blocked() const { return state_.load(std::memory_order_acquire) != 0; }
    // Called only at encoder initialization or with the timer drained.
    void reset() { state_.store(0, std::memory_order_release); }
private:
    static constexpr unsigned kSuspend = 1, kFlush = 2;
    std::atomic<unsigned> state_{0};
};
} // namespace aeld
