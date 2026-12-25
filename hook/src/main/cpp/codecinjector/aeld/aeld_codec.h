#pragma once

#include "codec_plugin.h"

namespace aeld {

// Apple AAC-ELD for AirPods, encoded with the stack's own FDK AAC encoder.
const port::CodecPlugin* plugin();
bool encoder_ready();
bool encoder_used();
void retire_for_peer();

}  // namespace aeld
