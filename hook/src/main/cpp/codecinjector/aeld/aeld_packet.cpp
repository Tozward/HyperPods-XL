#include "aeld_packet.h"

#include <string.h>
#include <time.h>

static uint64_t packetTimeUs() {
    timespec t{};
    clock_gettime(CLOCK_MONOTONIC, &t);
    return uint64_t(t.tv_sec) * 1000000 + t.tv_nsec / 1000;
}

namespace aeld {

void write_au_header(uint8_t* out, uint16_t sequence, uint16_t size) {
    out[0] = static_cast<uint8_t>(0xb0 | ((sequence >> 8) & 0x0f));
    out[1] = static_cast<uint8_t>(sequence & 0xff);
    out[2] = static_cast<uint8_t>(0x10 | ((size >> 8) & 0x0f));
    out[3] = static_cast<uint8_t>(size & 0xff);
}

Packetizer::Packetizer(uint16_t mtu, Allocate allocate, Enqueue enqueue)
    : allocate_(allocate), enqueue_(enqueue) {
    capacity_ = mtu > kRtpHeaderSize && mtu - kRtpHeaderSize < kPayloadMax ? mtu - kRtpHeaderSize
                                                                           : kPayloadMax;
}

bool Packetizer::add(const uint8_t* au, size_t size) {
    if (!au || size == 0 || size > kAuSizeMax) return false;
    const size_t bytes = kAuHeaderSize + size;
    if (bytes > capacity_ || (bytes_ + bytes > capacity_ && !flush())) {
        // Encoding has advanced even though the new AU never fit in a packet.
        discard(true);
        return false;
    }
    if (frames_ == 0 && max_frames_ == 2) first_us_ = packetTimeUs();
    write_au_header(staged_ + bytes_, sequence_, static_cast<uint16_t>(size));
    memcpy(staged_ + bytes_ + kAuHeaderSize, au, size);
    bytes_ += kAuHeaderSize + size;
    ++frames_;
    sequence_ = static_cast<uint16_t>((sequence_ + 1) & 0x0fff);
    return frames_ < max_frames_ || flush();
}

bool Packetizer::flush() {
    if (frames_ == 0) return true;
    auto* packet = static_cast<BtHdr*>(allocate_(kBufferBytes));
    const uint32_t frames = frames_;
    const size_t bytes = bytes_;
    const uint32_t timestamp = timestamp_;
    timestamp_ += frames * kSamplesPerFrame;
    frames_ = 0;
    bytes_ = 0;
    if (!packet) return false;
    memset(packet, 0, sizeof(BtHdr) + kMediaOffset);
    packet->len = static_cast<uint16_t>(bytes);
    packet->offset = kMediaOffset;
    packet->layer_specific = static_cast<uint16_t>(frames);
    auto* data = reinterpret_cast<uint8_t*>(packet + 1);
    // A2DP_GetPacketTimestamp reads the RTP timestamp from the start of the data.
    memcpy(data, &timestamp, sizeof(timestamp));
    memcpy(data + kMediaOffset, staged_, bytes);
    // On shennong the callback frees the packet when TX is flushing. Even a
    // false return transfers ownership. Never replay or access this buffer.
    if (max_frames_ == 2) {
        const uint64_t held = packetTimeUs() - first_us_;
        hold_us += held;
        if (held > max_hold_us) max_hold_us = held;
    }
    if (!enqueue_(packet, frames, frames * kPcmBytesPerFrame)) ++refusals_;
    return true;
}

void Packetizer::discard(bool encoded_pending) {
    if (encoded_pending) {
        sequence_ = static_cast<uint16_t>((sequence_ + 1) & 0x0fff);
        timestamp_ += kSamplesPerFrame;
    }
    // add() consumed an AU sequence number for every staged frame. Keep its
    // matching gap in the sample clock when flushing within the same stream.
    timestamp_ += frames_ * kSamplesPerFrame;
    frames_ = 0;
    bytes_ = 0;
}

void Packetizer::reset() {
    discard();
    refusals_ = 0;
    sequence_ = 1;
    timestamp_ = 0;
}

}  // namespace aeld
