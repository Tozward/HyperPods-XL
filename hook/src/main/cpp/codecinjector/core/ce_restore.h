#pragma once
#include <algorithm>
#include <cstddef>
#include <cstdint>

namespace port {
// shennong A2DP CE endpoint -4 dB -> standard endpoint -0.5 dB.
// Preserve stereo balance, no extra samples of delay, no gain on bypass.
// All samples are Q8.23 already clamped by the existing renderer.
struct CeRestore {
    static constexpr float limit = 1.49623566f; // 10^(3.5/20)
    float gain = 1.f;
    float ceiling[480]{};
    void reset() { gain = 1.f; }
    void apply(int32_t* pcm, size_t frames) {
        if (frames != 480) { reset(); return; }
        // Look ahead only within the already rendered block. Keep 0.5 dB
        // sample headroom where possible, never attenuate the original signal.
        float next = limit;
        for (size_t i = frames; i-- > 0;) {
            const int32_t l = pcm[2*i], r = pcm[2*i+1];
            const int32_t peak = std::max(l < 0 ? -l : l, r < 0 ? -r : r);
            const float cap = peak > 5292850 ? std::max(1.f, 7919440.f / peak) : limit;
            next = std::min(cap, std::min(limit, next + 0.005f));
            ceiling[i] = next;
        }
        for (size_t i = 0; i < frames; ++i) {
            gain = std::min(ceiling[i], gain + 0.00005f);
            pcm[2*i] = static_cast<int32_t>(pcm[2*i] * gain);
            pcm[2*i+1] = static_cast<int32_t>(pcm[2*i+1] * gain);
        }
    }
};
} // namespace port
