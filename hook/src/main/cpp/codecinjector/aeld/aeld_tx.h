#pragma once
#include <atomic>
#include <cstdint>

namespace aeld {
// Only the timer worker owns PCM, packet and encoder state. The BT stack may
// announce a suspend or post a feeding_flush from another thread. A failed
// suspend can reopen TX, but cannot cancel an actual feeding_flush.
class TxBoundary {
public:
    using Epoch = uint64_t;

    // The codec worker alone advances the epoch. Publish it before opening
    // FDK: a handoff during init must cancel that generation too.
    Epoch reset(bool observe = true) { return advance(observe ? kObserve : 0); }
    void close() { advance(kClosed); }
    Epoch epoch() const { return load() & ~kFlags; }
    bool publish(Epoch token) { return change(token, kReady, 0, kRetired); }
    bool ready() const { return (load() & (kReady | kRetired | kClosed)) == kReady; }
    void fail(Epoch token) { change(token, 0, kReady); }
    void suspend(Epoch token, bool value) {
        change(token, value ? kSuspend : 0, value ? 0 : kSuspend);
    }
    void suspend(bool value) { suspend(epoch(), value); }
    // A remote handoff ends this encoder generation. Neither a failed suspend
    // nor a feeding reset can make its remaining AUs valid on a different link.
    bool retire(Epoch token) { return change(token, kRetired, kReady); }
    void retire() { retire(epoch()); }
    bool retired() const { return (load() & kRetired) != 0; }
    // PLAYING can arrive after a short stream has already stopped. Remember
    // real input across suspend/reset, until the encoder generation changes.
    void note_pcm() {
        const auto state = load();
        if (!(state & kUsed)) change(state & ~kFlags, kUsed, 0);
    }
    bool used() const { return (load() & kUsed) != 0; }

    // Only before enqueue. A stack callback owns its buffer even on refusal.
    bool discard_retired(void* packet, void (*release)(void*)) const {
        if (!release || !retired()) return false;
        release(packet);
        return true;
    }
    bool feeding_reset(Epoch token) {
        return change(token, 0, kSuspend | kFlush | kReady, kRetired);
    }
    void feeding_reset() { feeding_reset(epoch()); }
    void flush(Epoch token) { change(token, kFlush, 0); }
    void flush() { flush(epoch()); }
    bool take_flush() {
        const auto s = load();
        return (s & kFlush) && change(s & ~kFlags, 0, kFlush);
    }
    bool blocked() const { return (load() & (kSuspend | kFlush | kRetired | kClosed)) != 0; }
    void observe_refusals(Epoch token) { change(token, kObserve, 0); }
    bool observes_refusals() const { return (load() & kObserve) != 0; }
private:
    static constexpr Epoch kSuspend = 1, kFlush = 2, kRetired = 4, kReady = 8,
                           kClosed = 16, kObserve = 32, kUsed = 64, kStep = 128, kFlags = kStep - 1;
    static_assert(std::atomic<Epoch>::is_always_lock_free);
    std::atomic<Epoch> state_{kObserve};
    Epoch load() const { return state_.load(std::memory_order_acquire); }
    Epoch advance(Epoch flags) {
        const auto next = epoch() + kStep;
        state_.store(next | flags, std::memory_order_release);
        return next;
    }
    bool change(Epoch token, Epoch set, Epoch clear, Epoch reject = 0) {
        auto s = load();
        while ((s & ~kFlags) == token && !(s & (kClosed | reject))) {
            if (state_.compare_exchange_weak(s, (s & ~clear) | set, std::memory_order_acq_rel))
                return true;
        }
        return false;
    }
};
} // namespace aeld
