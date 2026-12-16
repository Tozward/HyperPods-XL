#pragma once

#include <stddef.h>
#include <stdint.h>

namespace port {

bool maml_target_process();
void maml_install();
void maml_library_loaded(const char* name);
bool maml_installed();

}  // namespace port
