// MAML battery widget resources: the widget zip is read in-process by librust_maml_sdk.so, so its
// manifest and device icons are swapped by hooking the zip reader the resource loaders use
// (get_zip_file_bytes_safe).
//
// The manifest patch is computed here (the launcher never runs the module's Java side), and the
// icons are compiled in from the SF Symbol renders. Only manifests carrying the expected anchors
// are patched; anything else is left untouched.

#include "maml_widget.h"

#include <fcntl.h>
#include <link.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <atomic>
#include <mutex>
#include <string>
#include <vector>

#include "elf_symbols.h"
#include "maml_icons.h"
#include "maml_patch.h"
#include "port_api.h"

namespace port {
namespace {

constexpr char kMamlImage[] = "librust_maml_sdk.so";
// The crate hash in the mangled name changes between builds; the type path suffix is stable, so
// the reader is resolved from the image's own debugdata instead of a fixed offset.
constexpr char kZipEntrySymbol[] = "get_zip_file_bytes_safe";
constexpr char kResourceExistsSymbol[] = "ZipResourceLoader";
constexpr char kResourceExistsMethod[] = "resource_exists";

// Rust returns a Vec<u8> in three words: two equal length words around the pointer.
struct Bytes24 {
    uint64_t len_a;
    void* ptr;
    uint64_t len_b;
};
using GetEntry = void (*)(Bytes24* out, void* archive, const char* name, size_t name_len);
// fn resource_exists(&self, path: &str) -> bool
using ResourceExists = bool (*)(void* self, const char* name, size_t name_len);

GetEntry original;
ResourceExists original_exists;
std::mutex lock;
bool hooked;
std::atomic<bool> ready{false};

const char* kIcons[24] = {
    "assets/device_60.webp", "assets/device_dark_60.webp", "assets/device_dark21_60.webp",
    "assets/device_61.webp", "assets/device_dark_61.webp", "assets/device_dark21_61.webp",
    "assets/device_62.webp", "assets/device_dark_62.webp", "assets/device_dark21_62.webp",
    "assets/device_63.webp", "assets/device_dark_63.webp", "assets/device_dark21_63.webp",
    "assets/device_64.webp", "assets/device_dark_64.webp", "assets/device_dark21_64.webp",
    "assets/device_65.webp", "assets/device_dark_65.webp", "assets/device_dark21_65.webp",
    "assets/device_66.webp", "assets/device_dark_66.webp", "assets/device_dark21_66.webp",
    "assets/device_67.webp", "assets/device_dark_67.webp", "assets/device_dark21_67.webp",
};

bool same(const char* name, size_t len, const char* expected) {
    size_t n = strlen(expected);
    return len == n && memcmp(name, expected, n) == 0;
}

bool ok(const Bytes24* out) { return out && out->ptr && out->len_a > 0 && out->len_a == out->len_b; }

// Replaces the payload of a successful read with our bytes and frees the zip copy.
bool replace(Bytes24* out, const void* data, size_t size) {
    if (!ok(out) || !data || size == 0) return false;
    auto* copy = static_cast<uint8_t*>(malloc(size));
    if (!copy) return false;
    memcpy(copy, data, size);
    void* old = out->ptr;
    out->ptr = copy;
    out->len_a = size;
    out->len_b = size;
    free(old);
    return true;
}

const uint8_t* icon_for(const char* name, size_t name_len, size_t* size) {
    for (int i = 0; i < 24; ++i)
        if (same(name, name_len, kIcons[i])) {
            *size = icons::kSizes[i];
            return icons::kAll[i];
        }
    return nullptr;
}

// The replacement icons have no zip entry, so existence must be reported for them too.
bool hook_resource_exists(void* self, const char* name, size_t name_len) {
    if (original_exists(self, name, name_len)) return true;
    if (!ready.load(std::memory_order_acquire) || !name || !name_len) return false;
    size_t size = 0;
    return icon_for(name, name_len, &size) != nullptr;
}

void hook_get_entry(Bytes24* out, void* archive, const char* name, size_t name_len) {
    // The replacement icons have no zip entry, so the original read fails for them; serve ours
    // without consulting its result at all.
    if (out && name && name_len && ready.load(std::memory_order_acquire)) {
        size_t size = 0;
        const uint8_t* bytes = icon_for(name, name_len, &size);
        if (bytes) {
            auto* copy = static_cast<uint8_t*>(malloc(size));
            if (copy) {
                memcpy(copy, bytes, size);
                out->len_a = size;
                out->ptr = copy;
                out->len_b = size;
                info("icon_served", static_cast<int>(name_len), static_cast<int>(size));
                return;
            }
        }
    }
    original(out, archive, name, name_len);
    if (!name || !name_len || !ok(out)) return;
    if (same(name, name_len, "manifest.xml")) {
        std::string patched;
        {
            std::lock_guard<std::mutex> guard(lock);
            if (!patch_manifest(static_cast<const char*>(out->ptr), out->len_a, &patched)) return;
        }
        if (replace(out, patched.data(), patched.size()))
            info("manifest_patched", static_cast<int>(patched.size()), 0);
    }
}

bool find_image(char* path, size_t path_size, uintptr_t* base) {
    struct Search { char* path; size_t path_size; uintptr_t* base; bool found; }
        search{path, path_size, base, false};
    dl_iterate_phdr([](dl_phdr_info* entry, size_t, void* context) -> int {
        auto* s = static_cast<Search*>(context);
        if (!entry->dlpi_name) return 0;
        size_t len = strlen(entry->dlpi_name), suffix = sizeof(kMamlImage) - 1;
        if (len < suffix || strcmp(entry->dlpi_name + len - suffix, kMamlImage) != 0) return 0;
        if (len >= s->path_size) return 0;
        memcpy(s->path, entry->dlpi_name, len + 1);
        *s->base = entry->dlpi_addr;
        s->found = true;
        return 1;
    }, &search);
    return search.found;
}

}  // namespace

void maml_install() {
    std::lock_guard<std::mutex> guard(lock);
    if (hooked) return;
    char path[512]{};
    uintptr_t base = 0;
    if (!find_image(path, sizeof(path), &base)) return;
    void* target = resolve_symbol_containing(path, base, kZipEntrySymbol);
    if (!target) {
        info("maml_symbol_missing", 0, 0);
        return;
    }
    if (active_hook()(target, reinterpret_cast<void*>(&hook_get_entry),
                      reinterpret_cast<void**>(&original)) != 0 || !original) {
        info("maml_hook_failed", 0, 0);
        return;
    }
    void* exists = resolve_symbol_containing_both(path, base, kResourceExistsSymbol,
                                                  kResourceExistsMethod);
    if (exists && active_hook()(exists, reinterpret_cast<void*>(&hook_resource_exists),
                                reinterpret_cast<void**>(&original_exists)) == 0 && original_exists) {
        info("maml_exists_hooked", 1, 0);
    } else {
        original_exists = nullptr;
        info("maml_exists_missing", 0, 0);
    }
    ready.store(true, std::memory_order_release);
    hooked = true;
    info("maml_hook_installed", 1, 0);
}

bool maml_target_process() {
    char cmdline[64]{};
    int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t count = read(fd, cmdline, sizeof(cmdline) - 1);
    close(fd);
    return count > 0 && strcmp(cmdline, "com.miui.home") == 0;
}

void maml_library_loaded(const char* name) {
    if (!name) return;
    size_t len = strlen(name), suffix = sizeof(kMamlImage) - 1;
    if (len >= suffix && strcmp(name + len - suffix, kMamlImage) == 0) maml_install();
}

bool maml_installed() { return hooked; }

}  // namespace port
