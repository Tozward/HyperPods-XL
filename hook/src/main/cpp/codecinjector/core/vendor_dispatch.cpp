#include "vendor_dispatch.h"

#include <string.h>

namespace port {

int32_t VendorDispatch::source_index(const uint8_t* codec) const {
    return source_index(codec_for_info(codec), codec);
}

bool VendorDispatch::source_valid(const uint8_t* codec) const {
    return source_valid(codec_for_info(codec), codec);
}

int32_t VendorDispatch::source_index(const CodecPlugin* plugin, const uint8_t* codec) const {
    return plugin ? plugin->index : system_.source_index(codec);
}

bool VendorDispatch::source_valid(const CodecPlugin* plugin, const uint8_t* codec) const {
    return plugin ? plugin->source_valid(codec) : system_.source_valid(codec);
}

bool VendorDispatch::init_capability(int32_t index, void* capability) const {
    const CodecPlugin* plugin = codec_for_index(index);
    if (!plugin) return system_.init_capability(index, capability);
    auto* bytes = static_cast<uint8_t*>(capability);
    memset(bytes, 0, kCodecInfoSize);
    return plugin->init_capability(bytes);
}

const EncoderInterface* VendorDispatch::encoder(const uint8_t* codec) const {
    return encoder(codec_for_info(codec), codec);
}

bool VendorDispatch::build_header(const uint8_t* codec, BtHdr* packet, uint16_t frames) const {
    return build_header(codec_for_info(codec), codec, packet, frames);
}

bool VendorDispatch::packet_timestamp(const uint8_t* codec, const uint8_t* data,
                                      uint32_t* timestamp) const {
    return packet_timestamp(codec_for_info(codec), codec, data, timestamp);
}

const EncoderInterface* VendorDispatch::encoder(const CodecPlugin* plugin, const uint8_t* codec) const {
    return plugin ? plugin->encoder() : system_.encoder(codec);
}

bool VendorDispatch::build_header(const CodecPlugin* plugin, const uint8_t* codec,
                                  BtHdr* packet, uint16_t frames) const {
    return plugin ? plugin->build_header(codec, packet, frames)
                  : system_.build_header(codec, packet, frames);
}

bool VendorDispatch::packet_timestamp(const CodecPlugin* plugin, const uint8_t* codec,
                                      const uint8_t* data, uint32_t* timestamp) const {
    return plugin ? plugin->packet_timestamp(codec, data, timestamp)
                  : system_.packet_timestamp(codec, data, timestamp);
}

}  // namespace port
