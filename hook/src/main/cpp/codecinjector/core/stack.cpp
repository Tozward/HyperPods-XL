// Bluetooth stack adapter: resolves the stack by symbol name when libbluetooth_jni.so loads, adds
// the registered vendor codecs to A2DP codec initialization and vendor dispatch, and restarts the
// audio HAL software session when a codec's PCM rate changes.

#include "port_api.h"

#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <link.h>
#include <stdint.h>
#include <string.h>
#include <sys/system_properties.h>
#include <unistd.h>
#include <atomic>
#include <mutex>

#include "elf_symbols.h"
#include "maml_widget.h"
#include "registration.h"
#include "vendor_dispatch.h"

namespace port {
namespace {
using Hook = int (*)(void*, void*, void**);
using Unhook = int (*)(void*);
using Init = bool (*)(void*);
using Supports = bool (*)(int32_t);
using Construct = void (*)(void*, int32_t, bool);
using BaseConstruct = void (*)(void*, int32_t, uint64_t, const void*, int32_t);
using BaseDestroy = void (*)(void*);
using SizedDelete = void (*)(void*, size_t);
using IsSupported = bool (*)(void*, int32_t);
constexpr char kImage[] = "/apex/com.android.bt/lib64/libbluetooth_jni.so";
Hook hook;
Unhook unhook;
void* init_backup;
void* supports_backup;
void* construct_backup;
void* vendor_index_backup;
void* vendor_valid_backup;
void* vendor_init_backup;
void* vendor_encoder_backup;
void* header_backup;
void* timestamp_backup;
void* get_config_backup;
void* set_config_backup;
void* user_config_backup;
BaseConstruct base_construct;
BaseDestroy base_destroy;
SizedDelete sized_delete;
IsSupported is_supported;
unsigned int supports_logs;
unsigned int factory_answer_logs;
unsigned int vendor_logs;
std::atomic<bool> installed_hooks{false};
std::atomic<uint64_t> target_address{0};
thread_local bool peer_allows_eld = false;

class PeerSelection {
public:
    explicit PeerSelection(const uint8_t* address) : previous_(peer_allows_eld) {
        uint64_t value = 0;
        for (size_t i = 0; i < 6; ++i) value = (value << 8) | address[i];
        peer_allows_eld = value && value == target_address.load(std::memory_order_acquire);
    }
    ~PeerSelection() { peer_allows_eld = previous_; }

private:
    const bool previous_;
};

uint8_t get_config(uint8_t handle, const uint8_t* address, uint8_t* codec,
                   uint8_t* sep, uint8_t seid, uint8_t* protection_count, uint8_t* protection) {
    using Original = uint8_t (*)(uint8_t, const uint8_t*, uint8_t*, uint8_t*, uint8_t, uint8_t*, uint8_t*);
    PeerSelection peer(address);
    return reinterpret_cast<Original>(get_config_backup)(
        handle, address, codec, sep, seid, protection_count, protection);
}

void set_config(uint8_t handle, const uint8_t* address, const uint8_t* codec, uint8_t seid,
                uint8_t protection_count, const uint8_t* protection, uint8_t local_sep, uint8_t avdt) {
    using Original = void (*)(uint8_t, const uint8_t*, const uint8_t*, uint8_t,
                              uint8_t, const uint8_t*, uint8_t, uint8_t);
    PeerSelection peer(address);
    reinterpret_cast<Original>(set_config_backup)(
        handle, address, codec, seid, protection_count, protection, local_sep, avdt);
}

bool set_user_config(void* state, const uint8_t* address, const void* config, bool* restart) {
    using Original = bool (*)(void*, const uint8_t*, const void*, bool*);
    PeerSelection peer(address);
    return reinterpret_cast<Original>(user_config_backup)(state, address, config, restart);
}

bool logs_left(unsigned int* counter) {
    // Read first: once the limit is reached, no further atomic RMW is needed.
    if (__atomic_load_n(counter, __ATOMIC_RELAXED) >= 32U) return false;
    return __atomic_fetch_add(counter, 1U, __ATOMIC_RELAXED) < 32U;
}

bool original_init(void* codecs) { return reinterpret_cast<Init>(init_backup)(codecs); }
bool original_supports(int32_t index) {
    bool result = reinterpret_cast<Supports>(supports_backup)(index);
    if (codec_for_index(index) && logs_left(&supports_logs)) info("provider_supports", result, index);
    return result;
}
void original_construct(void* object, int32_t index, bool source) {
    reinterpret_cast<Construct>(construct_backup)(object, index, source);
}
void construct_base(void* object, const CodecPlugin& codec) {
    // libc++ short string holding the codec name.
    struct alignas(void*) ShortString { uint8_t bytes[24]; } name{};
    const size_t length = strnlen(codec.name, sizeof(name.bytes) - 2);
    name.bytes[0] = static_cast<uint8_t>(length * 2);
    memcpy(name.bytes + 1, codec.name, length);
    memset(object, 0, kCodecObjectSize);
    base_construct(object, codec.index, codec.codec_id, &name, codec.priority);
    info("codec_constructed", codec.index, 0);
}
void destroy_base(void* object) { base_destroy(object); }
void free_object(void* object, size_t size) { sized_delete(object, size); }

// Audio HAL software session restart on a PCM rate change. When the stack reconfigures the active
// stream it does not end the HAL session: setup_codec only sends the new PCM config as an update,
// which this audio HAL drops for A2DP software sessions ("ReportAudioConfigChanged invalid
// non-a2dpConfig type"), so the reopened output keeps the old rate (96 kHz PCM into a 48 kHz encoder
// sounds an octave low, the reverse plays fast). A session started afresh carries the right config,
// so after setup_codec the session is ended and started again when the rate changed.
//
// The same restart covers a codec switch between a registered (software encoded) codec and a
// built-in (offloaded) one during a connection. The AIDL layer's setup_codec then ends the old
// session itself, moving to the other HAL interface, but this stack skips start_session on a
// reconfiguration ("Ignore calling startSession()"): no session runs, the switch to AAC is silent
// and the A2DP device fails to connect again on the way back, so audio falls back to the speaker.
using SessionCall = void (*)();
using SetupCodec = bool (*)(const void*);
void* setup_codec_backup;
void* start_session_backup;
void* end_session_backup;
std::mutex session_mutex;
std::atomic<uint32_t> pending_encoder_rate{0};
uint32_t configured_rate;    // rate of the last setup_codec, 0 when not a registered codec
uint32_t session_rate;       // rate the running HAL session was started with, 0 when unknown
bool session_started;
bool session_registered;     // the running session was started for a registered codec

void observe_start_session() {
    reinterpret_cast<SessionCall>(start_session_backup)();
    std::lock_guard<std::mutex> lock(session_mutex);
    session_started = true;
    session_rate = configured_rate;
    session_registered = configured_rate != 0;
}
void observe_end_session() {
    reinterpret_cast<SessionCall>(end_session_backup)();
    std::lock_guard<std::mutex> lock(session_mutex);
    session_started = false;
    session_rate = 0;
}
bool observe_setup_codec(const void* config) {
    bool result = reinterpret_cast<SetupCodec>(setup_codec_backup)(config);
    if (!result) return false;
    bool need_restart = false;
    {
        std::lock_guard<std::mutex> lock(session_mutex);
        configured_rate = pending_encoder_rate.exchange(0, std::memory_order_acq_rel);
        const bool registered = configured_rate != 0;
        if (session_started && registered != session_registered) {
            info("session_switch", session_registered, registered);
            need_restart = true;
        } else if (session_started && session_rate && configured_rate && session_rate != configured_rate) {
            info("session_restart", static_cast<int>(session_rate), static_cast<int>(configured_rate));
            need_restart = true;
        }
    }
    if (need_restart) {
        observe_end_session();
        observe_start_session();
    }
    return true;
}

int32_t system_index(const uint8_t* codec) {
    return reinterpret_cast<int32_t (*)(const uint8_t*)>(vendor_index_backup)(codec);
}
bool system_valid(const uint8_t* codec) {
    return reinterpret_cast<bool (*)(const uint8_t*)>(vendor_valid_backup)(codec);
}
bool system_init_capability(int32_t index, void* capability) {
    return reinterpret_cast<bool (*)(int32_t, void*)>(vendor_init_backup)(index, capability);
}
const EncoderInterface* system_encoder(const uint8_t* codec) {
    return reinterpret_cast<const EncoderInterface* (*)(const uint8_t*)>(vendor_encoder_backup)(codec);
}
bool system_header(const uint8_t* codec, BtHdr* packet, uint16_t frames) {
    return reinterpret_cast<bool (*)(const uint8_t*, BtHdr*, uint16_t)>(header_backup)(codec, packet, frames);
}
bool system_timestamp(const uint8_t* codec, const uint8_t* data, uint32_t* timestamp) {
    return reinterpret_cast<bool (*)(const uint8_t*, const uint8_t*, uint32_t*)>(timestamp_backup)(codec, data, timestamp);
}
VendorDispatch dispatch({system_index, system_valid, system_init_capability,
                         system_encoder, system_header, system_timestamp});
int32_t route_index(const uint8_t* codec) {
    const CodecPlugin* plugin = codec_for_info(codec);
    int32_t result = dispatch.source_index(plugin, codec);
    if (plugin && logs_left(&vendor_logs)) info("vendor_source_index", result, 0);
    return result;
}
bool route_valid(const uint8_t* codec) {
    const CodecPlugin* plugin = codec_for_info(codec);
    bool result = dispatch.source_valid(plugin, codec);
    if (plugin && logs_left(&vendor_logs)) info("vendor_valid", result, codec[9]);
    return result;
}
bool route_init_capability(int32_t index, void* capability) {
    bool result = dispatch.init_capability(index, capability);
    if (codec_for_index(index) && logs_left(&vendor_logs)) info("vendor_sep_capability", result, index);
    return result;
}
const EncoderInterface* route_encoder(const uint8_t* codec) {
    const CodecPlugin* plugin = codec_for_info(codec);
    const EncoderInterface* result = dispatch.encoder(plugin, codec);
    if (plugin && logs_left(&vendor_logs)) info("vendor_encoder_interface", result != nullptr, 0);
    return result;
}
bool route_header(const uint8_t* codec, BtHdr* packet, uint16_t frames) {
    return dispatch.build_header(codec_for_info(codec), codec, packet, frames);
}
bool route_timestamp(const uint8_t* codec, const uint8_t* data, uint32_t* timestamp) {
    return dispatch.packet_timestamp(codec_for_info(codec), codec, data, timestamp);
}

// 0 = no call yet, 1 = accepted, -1 = rejected. The result belongs to
// registration, not to a later toggle of the preference.
std::atomic<int> di_registration{0};
std::atomic<int> di_vendor{-1};
bool observe_init(void* codecs) {
    info("vendor_di_registration", di_registration.load(std::memory_order_acquire),
         di_vendor.load(std::memory_order_relaxed));
    info("codec_init_begin", 0, 0);
    bool result = initialize_registration(codecs);
    info("codec_init_end", result, 0);
    if (result) {
        for (size_t i = 0; i < codec_count(); ++i) {
            info("codec_enabled", is_supported(codecs, codec_at(i)->index), codec_at(i)->index);
        }
    }
    return result;
}
bool observe_supports(int32_t index) {
    bool result = registration_supports(index);
    if (codec_for_index(index) && logs_left(&factory_answer_logs)) info("factory_answer", result, index);
    return result;
}
void observe_construct(void* object, int32_t index, bool source) {
    registration_construct(object, index, source);
}

struct Image {
    bool found;
    uintptr_t base;
};

// Verifies at runtime that A2dpCodecConfigExt's deleting destructor tail-calls ::operator delete(void*, size_t)
// with kCodecObjectSize so minor Bluetooth APEX updates work across Build IDs without risking layout mismatch.
bool verify_codec_object_size(const void* ext_d0, const void* sized_delete, size_t* detected_size) {
#if defined(__aarch64__)
    if (!ext_d0 || !sized_delete) return false;
    const auto* insns = reinterpret_cast<const uint32_t*>(ext_d0);
    const uintptr_t target = reinterpret_cast<uintptr_t>(sized_delete);
    constexpr size_t kMaxInsns = 64;
    for (size_t i = 0; i < kMaxInsns; ++i) {
        const uint32_t insn = insns[i];
        if (insn == 0xd65f03c0u) break;  // ret
        if ((insn & 0xfc000000u) != 0x14000000u) continue;  // b <imm26>
        int32_t imm26 = static_cast<int32_t>(insn & 0x03ffffffu);
        if (imm26 & 0x02000000) imm26 |= ~0x03ffffff;
        const uintptr_t dest = reinterpret_cast<uintptr_t>(&insns[i]) + (static_cast<intptr_t>(imm26) << 2);
        if (dest != target) continue;
        const size_t back_limit = i < 8 ? 0 : i - 8;
        for (size_t j = i; j > back_limit; --j) {
            const uint32_t prev = insns[j - 1];
            // movz w1, #imm16 (0x52800001) or movz x1, #imm16 (0xd2800001), hw=0
            if ((prev & 0x7fe0001fu) == 0x52800001u) {
                const size_t size = (prev >> 5) & 0xffffu;
                if (detected_size) *detected_size = size;
                return size == kCodecObjectSize;
            }
        }
        return false;
    }
    return false;
#else
    (void)ext_d0;
    (void)sized_delete;
    (void)detected_size;
    return false;
#endif
}

int find_image(dl_phdr_info* entry, size_t, void* context) {
    if (!entry->dlpi_name || strcmp(entry->dlpi_name, kImage) != 0) return 0;
    auto* image = static_cast<Image*>(context);
    image->found = true;
    image->base = entry->dlpi_addr;
    return 1;
}
bool target_process() {
    char cmdline[64]{};
    int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t count = read(fd, cmdline, sizeof(cmdline) - 1);
    close(fd);
    if (count <= 0 || strcmp(cmdline, "com.android.bluetooth") != 0) return false;
    char version[PROP_VALUE_MAX]{};
    __system_property_get("ro.mi.os.version.code", version);
    if (strcmp(version, "4") != 0) return false;
    __system_property_get("ro.build.version.sdk", version);
    return strcmp(version, "37") == 0;
}

// Optional SDP Device Identification (DID) vendor ID spoofing (0x004C / Apple Inc., Bluetooth SIG)
// to unlock AirPods multipoint / Smart Routing on Android. Only the first two uint16_t fields
// (vendor, vendor_id_source) of tSDP_DI_RECORD are touched so trailing array sizes stay opaque.
struct SdpDiRecordHeader {
    uint16_t vendor;
    uint16_t vendor_id_source;
};
using SetLocalDiRecord = uint8_t (*)(SdpDiRecordHeader*, uint32_t*);
void* di_record_backup;
std::atomic<bool> vendor_spoof_enabled{false};
std::atomic<bool> vendor_spoof_hooked{false};

// Android 17 on shennong has bool BTA_DmSetLocalDiRecord(record*).
// Its *callee*, SDP_SetLocalDiRecord, takes the handle pointer, not BTA.
bool observe_single_di_record(SdpDiRecordHeader* record) {
    auto original = reinterpret_cast<bool (*)(SdpDiRecordHeader*)>(di_record_backup);
    if (!original) return false;
    const bool enabled = record && vendor_spoof_enabled.load(std::memory_order_acquire);
    if (enabled) {
        record->vendor = 0x004C;
        record->vendor_id_source = 0x0001;
    }
    const int vendor = record ? record->vendor : -1;
    const bool ok = original(record);
    di_vendor.store(vendor, std::memory_order_relaxed);
    di_registration.store(ok ? 1 : -1, std::memory_order_release);
    info("vendor_di_result", ok ? 1 : -1, vendor);
    return ok;
}

uint8_t observe_set_local_di_record(SdpDiRecordHeader* record, uint32_t* handle) {
    auto original = reinterpret_cast<SetLocalDiRecord>(di_record_backup);
    if (!original) return 1;  // BTA_FAILURE
    if (record && vendor_spoof_enabled.load(std::memory_order_acquire)) {
        const uint16_t original_vendor = record->vendor;
        record->vendor = 0x004C;
        record->vendor_id_source = 0x0001;
        info("vendor_di_spoofed", static_cast<int>(original_vendor), 0x004C);
    }
    return original(record, handle);
}

void install_vendor_spoof(uintptr_t base) {
    void* single = nullptr;
    SymbolQuery query{"_Z22BTA_DmSetLocalDiRecordP15t_sdp_di_record", &single};
    resolve_symbols(kImage, base, &query, 1);
    void* target = single ? single : resolve_symbol_containing(kImage, base, "BTA_DmSetLocalDiRecord");
    if (!target) {
        info("vendor_di_unavailable", 0, 0);
        return;
    }
    void* callback = single ? reinterpret_cast<void*>(&observe_single_di_record)
                            : reinterpret_cast<void*>(&observe_set_local_di_record);
    info("vendor_di_arity", single ? 1 : 2, 0);
    const int hook_rc = hook(target, callback, &di_record_backup);
    if (hook_rc != 0 || !di_record_backup) {
        if (hook_rc == 0) unhook(target);
        info("vendor_di_hook_failed", 0, 0);
        return;
    }
    vendor_spoof_hooked.store(true, std::memory_order_release);
    info("vendor_di_installed", 1, vendor_spoof_enabled.load(std::memory_order_acquire) ? 1 : 0);
}

// Optional: without these symbols the codecs still work, only a rate change needs a reconnect.
void install_session_restart(uintptr_t base) {
    void* setup_target = nullptr;
    void* start_target = nullptr;
    void* end_target = nullptr;
    SymbolQuery queries[] = {
        {"_ZN9bluetooth5audio4a2dp11setup_codecERKNS1_24ahal_codec_configurationE", &setup_target},
        {"_ZN9bluetooth5audio4a2dp13start_sessionEv", &start_target},
        {"_ZN9bluetooth5audio4a2dp11end_sessionEv", &end_target},
    };
    constexpr size_t kCount = sizeof(queries) / sizeof(queries[0]);
    if (resolve_symbols(kImage, base, queries, kCount) != kCount) {
        info("session_restart_unavailable", 0, 0);
        return;
    }
    void* targets[] = {start_target, end_target, setup_target};
    void* replacements[] = {reinterpret_cast<void*>(&observe_start_session),
                            reinterpret_cast<void*>(&observe_end_session),
                            reinterpret_cast<void*>(&observe_setup_codec)};
    void** backups[] = {&start_session_backup, &end_session_backup, &setup_codec_backup};
    for (size_t i = 0; i < kCount; ++i) {
        const int hook_rc = hook(targets[i], replacements[i], backups[i]);
        if (hook_rc != 0 || !*backups[i]) {
            if (hook_rc == 0) unhook(targets[i]);
            for (size_t j = 0; j < i; ++j) unhook(targets[j]);
            info("session_restart_hook_failed", static_cast<int>(i), 0);
            return;
        }
    }
    info("session_restart_installed", 3, 0);
}

// Keeps the codecs whose encoder could be loaded.
size_t bind_codecs(const StackApi& stack) {
    const CodecPlugin* const* list = nullptr;
    size_t count = 0;
    port_codecs(&list, &count);
    const CodecPlugin* usable[kMaxCodecs];
    size_t kept = 0;
    for (size_t i = 0; i < count && kept < kMaxCodecs; ++i) {
        const bool bound = list[i]->bind(stack);
        info("codec_bound", bound, list[i]->index);
        if (bound) usable[kept++] = list[i];
    }
    set_codecs(usable, kept);
    return kept;
}

// Resolves and hooks the Bluetooth JNI image once; runs synchronously when the image is loaded, so
// the hooks are in place before JNI_OnLoad and the stack's codec initialization.
void install() {
    static std::mutex install_mutex;
    static bool attempted;
    std::lock_guard<std::mutex> lock(install_mutex);
    if (attempted) return;
    Image image{};
    dl_iterate_phdr(find_image, &image);
    if (!image.found) return;
    attempted = true;
    install_vendor_spoof(image.base);
    void* init_target = nullptr;
    void* supports_target = nullptr;
    void* construct_target = nullptr;
    void* vendor_index_target = nullptr;
    void* vendor_valid_target = nullptr;
    void* vendor_init_target = nullptr;
    void* vendor_encoder_target = nullptr;
    void* header_target = nullptr;
    void* timestamp_target = nullptr;
    void* base_construct_target = nullptr;
    void* base_destroy_target = nullptr;
    void* sized_delete_target = nullptr;
    void* ext_d0_target = nullptr;
    void* is_supported_target = nullptr;
    void* allocate_target = nullptr;
    void* get_config_target = nullptr;
    void* set_config_target = nullptr;
    void* user_config_target = nullptr;
    SymbolQuery queries[] = {
        {"_ZN10A2dpCodecs4initEv", &init_target},
        {"_ZN9bluetooth5audio4a2dp8provider14supports_codecE23btav_a2dp_codec_index_t",
         &supports_target},
        {"_ZN18A2dpCodecConfigExtC1E23btav_a2dp_codec_index_tb", &construct_target},
        {"_Z27A2DP_VendorSourceCodecIndexPKh", &vendor_index_target},
        {"_Z29A2DP_IsVendorSourceCodecValidPKh", &vendor_valid_target},
        {"_Z26A2DP_VendorInitCodecConfig23btav_a2dp_codec_index_tP14AvdtpSepConfig",
         &vendor_init_target},
        {"_Z30A2DP_VendorGetEncoderInterfacePKh", &vendor_encoder_target},
        {"_Z21A2DP_BuildCodecHeaderPKhP6BT_HDRt", &header_target},
        {"_Z23A2DP_GetPacketTimestampPKhS0_Pj", &timestamp_target},
        {"_ZN15A2dpCodecConfigC2E23btav_a2dp_codec_index_tN9bluetooth4a2dp7CodecIdERKNSt3__1"
         "12basic_stringIcNS4_11char_traitsIcEENS4_9allocatorIcEEEE26btav_a2dp_codec_priority_t",
         &base_construct_target},
        {"_ZN15A2dpCodecConfigD2Ev", &base_destroy_target},
        {"_ZdlPvm", &sized_delete_target},
        {"_ZN18A2dpCodecConfigExtD0Ev", &ext_d0_target},
        {"_ZN10A2dpCodecs16isSupportedCodecE23btav_a2dp_codec_index_t", &is_supported_target},
        {"_Z10osi_mallocm", &allocate_target},
        {"_Z25bta_av_co_audio_getconfighRK10RawAddressPhS2_hS2_S2_", &get_config_target},
        {"_Z25bta_av_co_audio_setconfighRK10RawAddressPKhhhS3_hh", &set_config_target},
        {"_ZN7BtaAvCo18SetCodecUserConfigERK10RawAddressRK24btav_a2dp_codec_config_tPb",
         &user_config_target},
    };
    constexpr size_t kQueries = sizeof(queries) / sizeof(queries[0]);
    size_t resolved = resolve_symbols(kImage, image.base, queries, kQueries);
    for (size_t i = 0; i < kQueries; ++i)
        if (!*queries[i].address) info("symbol_missing", static_cast<int>(i), 0);
    if (resolved != kQueries) return;
    size_t detected_size = 0;
    if (!verify_codec_object_size(ext_d0_target, sized_delete_target, &detected_size)) {
        info("unsupported_bluetooth_abi", static_cast<int>(detected_size),
             static_cast<int>(kCodecObjectSize));
        return;
    }
    if (bind_codecs({reinterpret_cast<Allocate>(allocate_target), kImage, image.base}) == 0) {
        info("no_codecs", 0, 0);
        return;
    }
    base_construct = reinterpret_cast<BaseConstruct>(base_construct_target);
    base_destroy = reinterpret_cast<BaseDestroy>(base_destroy_target);
    sized_delete = reinterpret_cast<SizedDelete>(sized_delete_target);
    is_supported = reinterpret_cast<IsSupported>(is_supported_target);
    bind_registration({{original_init, original_supports, original_construct, construct_base},
                       destroy_base, free_object});
    void* targets[] = {supports_target,      construct_target,      vendor_index_target,
                       vendor_valid_target,  vendor_init_target,    vendor_encoder_target,
                       header_target,        timestamp_target,      get_config_target,
                       set_config_target,    user_config_target,    init_target};
    void* replacements[] = {reinterpret_cast<void*>(&observe_supports),
                            reinterpret_cast<void*>(&observe_construct),
                            reinterpret_cast<void*>(&route_index),
                            reinterpret_cast<void*>(&route_valid),
                            reinterpret_cast<void*>(&route_init_capability),
                            reinterpret_cast<void*>(&route_encoder),
                            reinterpret_cast<void*>(&route_header),
                            reinterpret_cast<void*>(&route_timestamp),
                            reinterpret_cast<void*>(&get_config),
                            reinterpret_cast<void*>(&set_config),
                            reinterpret_cast<void*>(&set_user_config),
                            reinterpret_cast<void*>(&observe_init)};
    void** backups[] = {&supports_backup, &construct_backup, &vendor_index_backup,
                        &vendor_valid_backup, &vendor_init_backup, &vendor_encoder_backup,
                        &header_backup, &timestamp_backup, &get_config_backup,
                        &set_config_backup, &user_config_backup, &init_backup};
    constexpr int count = sizeof(targets) / sizeof(targets[0]);
    for (int i = 0; i < count; ++i) {
        int result = hook(targets[i], replacements[i], backups[i]);
        if (result != 0 || !*backups[i]) {
            if (result == 0) unhook(targets[i]);
            for (int j = i - 1; j >= 0; --j) unhook(targets[j]);
            info("hook_failed", i, 0);
            return;
        }
    }
    info("installed", count, static_cast<int>(codec_count()));
    installed_hooks.store(true, std::memory_order_release);
    install_session_restart(image.base);
}
void library_loaded(const char* name, void*) {
    if (!name) return;
    if (maml_target_process()) {
        maml_library_loaded(name);
        return;
    }
    size_t length = strlen(name), suffix = sizeof("libbluetooth_jni.so") - 1;
    if (length >= suffix && strcmp(name + length - suffix, "libbluetooth_jni.so") == 0) install();
}
}  // namespace

void info(const char* event, int a, int b) {
    __android_log_print(ANDROID_LOG_WARN, "HyperPods-Audio", "stage=module event=%s pid=%d a=%d b=%d",
                        event, getpid(), a, b);
}

Hook active_hook() { return hook; }
Unhook active_unhook() { return unhook; }

bool installed() { return installed_hooks.load(std::memory_order_acquire); }

bool vendor_spoof_installed() { return vendor_spoof_hooked.load(std::memory_order_acquire); }

void set_vendor_spoof_enabled(bool enabled) {
    bool previous = vendor_spoof_enabled.exchange(enabled, std::memory_order_acq_rel);
    if (previous != enabled) {
        info("vendor_di_toggle", enabled ? 1 : 0, vendor_spoof_hooked.load(std::memory_order_acquire) ? 1 : 0);
    }
}

bool selection_allowed() { return peer_allows_eld; }

void set_target(uint64_t address) {
    target_address.store(address, std::memory_order_release);
}

DolbyHalStage& spatial() {
    static auto* stage = new DolbyHalStage();
    return *stage;
}

void note_encoder_rate(uint32_t rate) {
    pending_encoder_rate.store(rate, std::memory_order_release);
}

}  // namespace port

using NativeOnModuleLoaded = void (*)(const char*, void*);
struct NativeAPIEntries {
    uint32_t version;
    port::Hook hook_func;
    port::Unhook unhook_func;
};
extern "C" __attribute__((visibility("default"), used))
NativeOnModuleLoaded native_init(const NativeAPIEntries* api) {
    if (!api || !api->hook_func || !api->unhook_func) return nullptr;
    const bool bluetooth = port::target_process();
    const bool maml = !bluetooth && port::maml_target_process();
    if (!bluetooth && !maml) return nullptr;
    port::hook = api->hook_func;
    port::unhook = api->unhook_func;
    if (maml) {
        port::maml_install();
        return port::library_loaded;
    }
    port::install();  // the image may already be loaded; otherwise library_loaded() installs it
    return port::library_loaded;
}
