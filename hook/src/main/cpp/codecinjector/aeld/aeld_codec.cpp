// AAC-ELD as a core codec plugin: Apple's codec information and negotiation, and a software
// encoder (the stack's FDK, Apple's AU framing) with Dolby spatial rendering before encoding.

#include "aeld_codec.h"
#include "aeld_timing.h"
#include "audio_reports.h"
#include <android/log.h>
#include <unistd.h>
#include <time.h>

#include <string.h>
#include <sys/system_properties.h>

#include "aeld_codec_info.h"
#include "aeld_codec_state.h"
#include "aeld_fdk.h"
#include "aeld_packet.h"
#include "aeld_source.h"
#include "elf_symbols.h"
#include "port_api.h"

namespace aeld {
namespace {
using port::EncoderInterface;
using port::info;
using port::PeerParams;

FdkApi fdk_api{};
EldEncoder encoder;
Packetizer packets;
Source source;
Read read_pcm;
Enqueue system_enqueue;
Allocate allocate;
unsigned int enqueue_logs;
bool hidl_session = false;
TxBoundary tx;
void* set_flush_backup = nullptr;
Enqueue stack_enqueue = nullptr;
void (*stack_free)(void*) = nullptr;
bool observe_suspend = false;
unsigned stream_id = 0;
uint64_t previous_tick = 0, previous_packet = 0;

uint64_t now_us() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return uint64_t(ts.tv_sec) * 1000000 + ts.tv_nsec / 1000;
}

struct Window {
    TimingWindow timing;
    int worker = 0;
    unsigned ticks = 0, idle = 0, need = 0, packets = 0, frames = 0, refused = 0;
    unsigned refused_aus = 0, blocked = 0, raced = 0, deferred = 0;
    unsigned discarded_aus = 0, discarded_dolby = 0, discarded_pcm = 0;
    unsigned flush = 0, reset = 0;
    unsigned cancelled = 0, retired_in_flight = 0;
    size_t queue_peak = 0;
    unsigned samples = 0;
} window;

// AOSP's local suspend request closes TX before the encoder timer stops.
// Close our gate before the setter, reopen only after a failed suspend has
// cleared TX. Normal stop/start also clears the gate in feeding_reset.
void observe_tx_flush(bool flushing) {
    const auto token = tx.epoch();
    auto original = reinterpret_cast<void (*)(bool)>(set_flush_backup);
    if (flushing) tx.suspend(token, true);
    original(flushing);
    if (!flushing) tx.suspend(token, false);
}

void bind_tx_observer(const port::StackApi& stack) {
    char device[PROP_VALUE_MAX]{};
    __system_property_get("ro.product.device", device);
    if (strcmp(device, "shennong") || set_flush_backup) return;
    void *setter = nullptr, *enqueue = nullptr, *release = nullptr;
    port::SymbolQuery queries[] = {
        {"_Z29btif_a2dp_source_set_tx_flushb", &setter},
        {"_ZL33btif_a2dp_source_enqueue_callbackP6BT_HDRmj", &enqueue},
        {"_Z8osi_freePv", &release},
    };
    auto hook = port::active_hook();
    auto unhook = port::active_unhook();
    if (!hook || !unhook || port::resolve_symbols(stack.image, stack.base, queries, 3) < 2 ||
        !setter || !enqueue) {
        info("aeld_tx_observer_missing", 0, 0);
        return;
    }
    const int rc = hook(setter, reinterpret_cast<void*>(&observe_tx_flush), &set_flush_backup);
    if (rc || !set_flush_backup) {
        if (!rc) unhook(setter);
        set_flush_backup = nullptr;
        info("aeld_tx_observer_failed", rc, 0);
        return;
    }
    stack_enqueue = reinterpret_cast<Enqueue>(enqueue);
    stack_free = reinterpret_cast<void (*)(void*)>(release);
}

bool first(unsigned int* counter, unsigned int limit) {
    return __atomic_fetch_add(counter, 1U, __ATOMIC_RELAXED) < limit;
}

int16_t to_pcm16(int32_t q823) {
    const int32_t value = (q823 + 0x80) >> 8;
    return static_cast<int16_t>(value > 32767 ? 32767 : value < -32768 ? -32768 : value);
}

// Dolby works on Q8.23 samples (the SSC encoder's input format).
bool spatialize(int16_t* pcm, size_t frames, bool resume) {
    // System Spatializer has already produced binaural PCM. Avoid a redundant
    // Q8.23 round trip and a render lock on every encoder callback.
    if (port::spatial().uses_system_spatializer()) return true;
    int32_t samples[kFrameSamples * 2];
    for (size_t i = 0; i < frames * 2; ++i) samples[i] = int32_t{pcm[i]} * 256;
    if (!port::spatial().processEld(samples, frames, resume)) return false;
    for (size_t i = 0; i < frames * 2; ++i) pcm[i] = to_pcm16(samples[i]);
    return true;
}

int encode_frame(void*, const int16_t* pcm, uint8_t* out, size_t capacity) {
    if (!hidl_session) return encoder.encode(pcm, out, capacity);
    const auto start = now_us();
    const int n = encoder.encode(pcm, out, capacity);
    window.timing.encode = std::max(window.timing.encode, TimingWindow::span(now_us(), start));
    return n;
}

uint32_t measure_read(uint8_t* pcm, uint32_t size) {
    const auto start = now_us();
    const auto n = read_pcm(pcm, size);
    if (n) tx.note_pcm();
    const auto elapsed = TimingWindow::span(now_us(), start);
    window.timing.read = std::max(window.timing.read, elapsed);
    window.timing.readSlow += elapsed > 5000;
    window.timing.pcm(n, size);
    return n;
}

void* allocate_for_tx(size_t bytes) {
    // Avoid allocating a packet for an already suspended stream.
    if (tx.blocked()) return nullptr;
    if (!hidl_session) return allocate(bytes);
    const auto start = now_us();
    void* p = allocate(bytes);
    window.timing.allocate = std::max(window.timing.allocate, TimingWindow::span(now_us(), start));
    return p;
}

bool observe_enqueue(port::BtHdr* packet, size_t frames, uint32_t pcm_bytes) {
    const uint16_t length = packet->len;
    const auto start = hidl_session ? now_us() : 0;
    // A peer may have taken over during allocation or packet assembly.
    // Only the matched stack allocator can release a not-yet-submitted packet.
    if (observe_suspend && tx.discard_retired(packet, stack_free)) {
        ++window.cancelled;
        window.discarded_aus += frames;
        return false;
    }
    const bool result = system_enqueue(packet, frames, pcm_bytes);
    if (hidl_session) {
        if (result && tx.retired()) ++window.retired_in_flight;
        const auto end = now_us();
        const auto elapsed = TimingWindow::span(end, start);
        window.timing.enqueue = std::max(window.timing.enqueue, elapsed);
        window.timing.writeSlow += elapsed > 5000;
        if (result) window.timing.packet(end, previous_packet);
        ++window.packets;
        window.frames += frames;
        if (!result) {
            ++window.refused;
            window.refused_aus += frames;
            if (tx.blocked()) ++window.raced;
        }
    }
    if (first(&enqueue_logs, 3U)) {
        const auto report = [result, length] { info("aeld_enqueue", result, length); };
        if (hidl_session) port::audioReports.post(report);
        else report();
    }
    return result;
}

void count_boundary() {
    if (!hidl_session) return;
    window.discarded_aus += packets.pending_frames() + source.awaiting_packet();
    window.discarded_dolby += source.awaiting_dolby();
    window.discarded_pcm += source.buffered_bytes();
}

void report_window() {
    port::audioReports.post([w=window, stream=stream_id, hold=packets.hold_us, longest=packets.max_hold_us,
            lost=port::audioReports.losses(), end=now_us()] {
        const auto& t = w.timing;
        __android_log_print(ANDROID_LOG_WARN, "HyperPods-Audio",
            "stage=aeld event=window tid=%d endUs=%llu ticks=%u packets=%u frames=%u idle=%u short=%u "
            "queuePeak=%zu samples=%u refused=%u refusedAu=%u blocked=%u raced=%u flush=%u reset=%u "
            "discardedAu=%u discardedDolby=%u discardedBytes=%u deferred=%u holdUs=%llu maxHoldUs=%llu lostReports=%u "
            "stream=%u cancelled=%u inFlightAtRetire=%u",
            w.worker, (unsigned long long)end, w.ticks, w.packets, w.frames, w.idle, w.need,
            w.queue_peak, w.samples, w.refused, w.refused_aus, w.blocked, w.raced, w.flush, w.reset,
            w.discarded_aus, w.discarded_dolby, w.discarded_pcm, w.deferred,
            (unsigned long long)hold, (unsigned long long)longest, lost, stream, w.cancelled, w.retired_in_flight);
        __android_log_print(ANDROID_LOG_WARN, "HyperPods-Audio",
            "stage=aeld event=deadline tid=%d endUs=%llu tickGapUs=%u packetGapUs=%u callbackUs=%u "
            "readUs=%u encodeUs=%u allocUs=%u enqueueUs=%u ticksOver15=%u packetsOver30=%u "
            "callbacksOver10=%u readsOver5=%u writesOver5=%u maxBurst=%u "
            "emptyReads=%u partialReads=%u packetGapEndUs=%llu",
            w.worker, (unsigned long long)end, t.tickGap, t.packetGap, t.callback,
            t.read, t.encode, t.allocate, t.enqueue, t.lateTicks, t.latePackets, t.slow,
            t.readSlow, t.writeSlow, t.maxBurst, t.emptyReads, t.partialReads,
            (unsigned long long)t.packetGapEnd);
    });
    packets.hold_us = packets.max_hold_us = 0;
    window = {};
}

void release_resources() {
    count_boundary();
    if (hidl_session && (window.ticks || window.reset || window.flush)) {
        report_window();
    }
    port::audioReports.stop();
    previous_tick = previous_packet = 0;
    hidl_session = false;
    observe_suspend = false;
    port::spatial().stop();
    encoder.close();
    packets.reset();
    source.reset();
    read_pcm = nullptr;
}

void cleanup() {
    tx.close();
    release_resources();
}

void init(const PeerParams* peer, void*, Read read, Enqueue enqueue) {
    const auto token = tx.reset(false);
    release_resources();
    ++stream_id;
    if (!encoder.open()) {
        info("aeld_encoder_open_failed", static_cast<int>(encoder.last_error()), 0);
        return;
    }
    read_pcm = read;
    system_enqueue = enqueue;
    enqueue_logs = 0;
    info("dolby_started", port::spatial().start(48000, kFrameSamples), 0);
    hidl_session = port::spatial().uses_hidl();
    packets = Packetizer(peer->mtu, allocate_for_tx, observe_enqueue);
    if (hidl_session && !port::audioReports.start()) info("audio_reports_unavailable", 0, 0);
    observe_suspend = hidl_session && stack_enqueue && enqueue == stack_enqueue;
    if (observe_suspend) tx.observe_refusals(token);
    if (hidl_session) info("aeld_tx_observer", observe_suspend, stack_enqueue != nullptr);
    packets.use_pairs(hidl_session);
    source.center_ticks(hidl_session);
    window = {};
    if (!tx.publish(token)) return;
    info("aeld_encoder_init", peer->mtu, static_cast<int>(packets.capacity()));
    port::note_encoder_rate(48000);
}

// Suspend / start: AAC-ELD predicts across frames, so after a gap the decoder only recovers from a
// fresh encoder and a new AU sequence.
void feeding_reset() {
    const auto token = tx.epoch();
    const bool reopen = tx.feeding_reset(token);
    previous_tick = previous_packet = 0;
    count_boundary();
    if (hidl_session) ++window.reset;
    source.reset();
    packets.reset();
    port::spatial().reset();
    if (!read_pcm || !reopen || tx.retired()) return;
    if (!encoder.open()) {
        info("aeld_encoder_open_failed", static_cast<int>(encoder.last_error()), 1);
    } else {
        tx.publish(token);
    }
}

void feeding_flush() {
    // The stack may call this outside the timer worker. Drain on that worker
    // before reading more PCM; a stop with no next tick resets everything.
    tx.flush();
}

uint64_t interval_ms() { return 10; }
int effective_frame_size() { return static_cast<int>(packets.capacity()); }

void send_frames(uint64_t timestamp_us) {
    if (!tx.ready() || !encoder.is_open() || !read_pcm) return;
    const auto start = hidl_session ? now_us() : 0;
    if (tx.take_flush()) {
        previous_tick = previous_packet = 0;
        count_boundary();
        if (hidl_session) {
            ++window.flush;
            port::spatial().reset();
        }
        source.flush(packets);
    }
    const auto frames_before = window.frames;
    if (hidl_session && !window.worker) window.worker = gettid();
    const Result result = source.tick(timestamp_us, hidl_session ? measure_read : read_pcm, nullptr, encode_frame, nullptr,
                                      &packets, spatialize, &tx);
    if (hidl_session) {
        if (result == Result::kSuspended) previous_tick = previous_packet = 0;
        else window.timing.tick(start, previous_tick);
        window.timing.finish(now_us(), start, window.frames - frames_before);
        window.idle += result == Result::kIdle;
        window.need += result == Result::kNeedPcm;
        window.blocked += result == Result::kSuspended;
        window.deferred += result == Result::kDeferred;
        if (++window.ticks == 500) report_window();
    }
    if (result == Result::kReadError || result == Result::kEncodeError) {
        tx.fail(tx.epoch());
        info("aeld_fault", static_cast<int>(result), static_cast<int>(encoder.last_error()));
    } else if (result == Result::kSendError) {
        packets.discard();
        info("aeld_send_drop", static_cast<int>(result), 0);
    }
}

// Like send_frames, the stack calls this on the encoder worker.
void set_transmit_queue_length(size_t length) {
    if (!hidl_session) return;
    if (length > window.queue_peak) window.queue_peak = length;
    ++window.samples;
}

const EncoderInterface kEncoder{
    init, cleanup, feeding_reset, feeding_flush, interval_ms, effective_frame_size,
    send_frames, set_transmit_queue_length,
};

bool bind(const port::StackApi& stack) {
    if (!stack.allocate || !resolve_fdk(stack.image, stack.base, &fdk_api)) {
        info("aeld_fdk_unavailable", 0, 0);
        return false;
    }
    allocate = stack.allocate;
    encoder.bind(fdk_api);
    bind_tx_observer(stack);
    return true;
}

bool source_valid(const uint8_t* codec) { return supports_profile(codec); }

bool init_capability(uint8_t* capability) {
    make_capability(capability);
    return true;
}

const EncoderInterface* get_encoder() { return &kEncoder; }

// No codec header: the payload is the AU-header/AU sequence.
bool build_header(const uint8_t*, port::BtHdr*, uint16_t) { return true; }

bool packet_timestamp(const uint8_t*, const uint8_t* data, uint32_t* timestamp) {
    memcpy(timestamp, data, sizeof(*timestamp));
    return true;
}

const port::CodecPlugin kPlugin{
    "AAC-ELD",
    kIndex,
    UINT64_C(0x0000008001004cff),  // 0xff | vendor << 8 | codec << 24
    1000000,  // Prefer AAC-ELD when negotiation belongs to the bound AirPods.
    make_codec_table,
    bind,
    is_aac_eld,
    source_valid,
    init_capability,
    get_encoder,
    build_header,
    packet_timestamp,
};
}  // namespace

const port::CodecPlugin* plugin() { return &kPlugin; }

void retire_for_peer() {
    tx.retire();
}

bool encoder_ready() { return tx.ready(); }
bool encoder_used() { return tx.used(); }

}  // namespace aeld
