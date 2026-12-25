#pragma once
#include <cstddef>
#include <cstdint>

namespace port {
// HIDL stereo at 48 kHz. Bridge the boundary only when the source changes.
// A convex combination stays between the old sample and the current sample.
struct HidlTransition {
    bool valid = false, lastRendered = false;
    int32_t last[2]{};
    void bridge(int32_t* pcm, size_t frames, bool rendered) {
        if (frames == 0) return;
        constexpr size_t width = 48;
        if (valid && rendered != lastRendered && frames >= width) {
            for (size_t n = 0; n < width; ++n) {
                const int64_t i = static_cast<int64_t>(n);
                for (size_t c = 0; c < 2; ++c) {
                    auto& sample = pcm[2*n+c];
                    sample = static_cast<int32_t>(((47-i)*last[c] + i*sample) / 47);
                }
            }
        }
        last[0] = pcm[2*frames-2];
        last[1] = pcm[2*frames-1];
        valid = true;
        lastRendered = rendered;
    }
};
} // namespace port
