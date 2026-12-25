#pragma once
#include <cstdint>
#include <algorithm>
namespace aeld {
struct TimingWindow {
    unsigned tickGap = 0, packetGap = 0, read = 0, encode = 0, allocate = 0, enqueue = 0;
    unsigned callback = 0, lateTicks = 0, latePackets = 0, slow = 0, maxBurst = 0;
    unsigned readSlow = 0, writeSlow = 0;
    static unsigned span(uint64_t t, uint64_t prev) {
        return t > prev ? static_cast<unsigned>(std::min<uint64_t>(t-prev, UINT32_MAX)) : 0;
    }
    void tick(uint64_t now, uint64_t& last) {
        const unsigned elapsed = last ? span(now, last) : 0;
        last = now;
        tickGap = std::max(tickGap, elapsed);
        lateTicks += elapsed > 15000;
    }
    void packet(uint64_t now, uint64_t& last) {
        const unsigned elapsed = last ? span(now, last) : 0;
        last = now;
        packetGap = std::max(packetGap, elapsed);
        latePackets += elapsed > 30000;
    }
    void finish(uint64_t now, uint64_t start, unsigned burst) {
        const unsigned elapsed = span(now, start);
        callback = std::max(callback, elapsed);
        slow += elapsed > 10000;
        maxBurst = std::max(maxBurst, burst);
    }
};
} // namespace aeld
