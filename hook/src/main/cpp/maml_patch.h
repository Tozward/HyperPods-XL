#pragma once

#include <stddef.h>
#include <string>

namespace port {

// Rewrites the battery widget manifest so the AirPods rings come from the extra hp* columns the
// provider exports. Returns false when the manifest lacks the anchors (another theme build).
bool patch_manifest(const char* input, size_t size, std::string* output);

}  // namespace port
