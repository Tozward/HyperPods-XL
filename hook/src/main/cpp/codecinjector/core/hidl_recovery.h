#pragma once
#include <cstdint>

namespace port {
// A single pending FMQ request, resumed only with its original PCM block.
// No extra frame in steady state. Never wait a whole tick on the A2DP thread.
struct HidlRecovery {
    enum class Result { ready, deferred, expired };
    int64_t started = 0;
    template<class Client>
    Result collect(Client& client, int64_t now, bool resume, bool allow,
                   unsigned& unclaimed, unsigned& busy) {
        if (!resume) {
            started = now;
            if (client.waitUntil(now + 5000)) return Result::ready;
            const auto state = client.state();
            if (state & 2u) ++unclaimed;
            else if (!(state & 1u)) ++busy;
        }
        const int64_t limit = started + 30000;
        int64_t until = resume ? now + 2000 : started + (allow ? 7000 : 19000);
        if (until > limit) until = limit;
        if (client.waitUntil(until) || client.available()) return Result::ready;
        // A delayed tick may start an FMQ request late in a catch-up burst.
        // Count real elapsed time: three early callbacks can arrive before
        // the 30 ms deadline. Each still waits at most 2 ms when resuming.
        if (!allow || client.nowUs() >= limit) return Result::expired;
        return Result::deferred;
    }
};
} // namespace port
