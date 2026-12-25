#include "aeld_source.h"

#include <string.h>
#include <algorithm>

namespace aeld {

size_t Source::due(uint64_t now_us) {
    if (!started_) {
        started_ = true;
        last_us_ = now_us;
        carry_us_ = phase_;
        return 1;
    }
    if (now_us <= last_us_) {
        last_us_ = now_us;
        return 0;
    }
    const uint64_t elapsed = now_us - last_us_;
    last_us_ = now_us;
    if (elapsed > kMaxElapsedMicros) {
        held_ = false;
        debt_ = 0;
        // A late tick drops old *whole* stereo samples, not the byte
        // position of this continuous PCM stream. An odd short read followed
        // by a stall must not turn high bytes into low bytes or swap L/R.
        // A real flush or a new stream calls reset() and keeps no bytes.
        constexpr size_t stride = kPcmBytesPerFrame / kSamplesPerFrame;
        const size_t tail = buffered_ % stride;
        if (tail) memmove(pcm_, pcm_ + buffered_ - tail, tail);
        buffered_ = tail;
        carry_us_ = phase_;
        return 1;
    }
    const uint64_t total = carry_us_ + elapsed;
    carry_us_ = total % kFrameMicros;
    const uint64_t frames = total / kFrameMicros;
    return frames > kMaxFramesPerTick ? kMaxFramesPerTick : static_cast<size_t>(frames);
}

Result Source::tick(uint64_t now_us, Read read, Process process, EncodeFrame encode, void* context,
                    Packetizer* packets, ResumeProcess render, const TxBoundary* tx) {
    Result result = Result::kIdle;
    auto suspended = [&] {
        // Do not accrue a catch-up burst during a pause. Only feeding_reset
        // or feeding_flush discards a partially filled block or pending AU.
        started_ = false;
        debt_ = 0;
        return Result::kSuspended;
    };
    if (tx && tx->blocked()) return suspended();
    const size_t elapsed = due(now_us);
    const size_t count = std::min(kMaxFramesPerTick, elapsed + debt_);
    debt_ = 0;
    for (size_t n = count; n > 0; --n) {
        if (tx && tx->blocked()) return suspended();
        if (!held_ && !pending_au_ && buffered_ != kPcmBytesPerFrame) {
            const uint32_t remaining = static_cast<uint32_t>(kPcmBytesPerFrame - buffered_);
            const uint32_t bytes = read(pcm_ + buffered_, remaining);
            if (bytes > remaining) return Result::kReadError;
            buffered_ += bytes;
            if (tx && tx->blocked()) return suspended();
            if (buffered_ != kPcmBytesPerFrame) {
                // On a partial read keep one credit for finishing this frame.
                // Repeated short reads never build up more than that credit.
                // Empty reads alone create no debt. The legacy path is unchanged.
                if (phase_) debt_ = std::max(n - 1, size_t(buffered_ != 0));
                return Result::kNeedPcm;
            }
        }
        if (!pending_au_) {
            buffered_ = 0;
            int16_t samples[kSamplesPerFrame * 2];
            memcpy(samples, pcm_, sizeof(samples));
            if (render && !render(samples, kSamplesPerFrame, held_)) {
                held_ = true;
                debt_ = n;
                return (tx && tx->blocked()) ? suspended() : Result::kDeferred;
            }
            held_ = false;
            if (!render && process) process(samples, kSamplesPerFrame);
            const int size = encode(context, samples, au_, sizeof(au_));
            if (size < 0 || static_cast<size_t>(size) > kAuSizeMax) return Result::kEncodeError;
            if (size == 0) continue;
            pending_au_ = static_cast<size_t>(size);
        }
        if (tx && tx->blocked()) return suspended();
        const size_t size = pending_au_;
        pending_au_ = 0;
        const auto refused = packets->refusals();
        if (!packets->add(au_, size)) return Result::kSendError;
        if (tx && refused != packets->refusals() && tx->observes_refusals()) return Result::kRefused;
        result = Result::kSent;
    }
    return result;
}

void Source::reset() {
    pending_au_ = 0;
    held_ = false;
    debt_ = 0;
    buffered_ = 0;
    last_us_ = 0;
    carry_us_ = 0;
    started_ = false;
}

}  // namespace aeld
