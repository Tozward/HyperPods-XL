#include "dolby_hal_stage.h"
#include "audio_reports.h"
#include "dolby_hidl.h"
#include "hidl_transition.h"
#include "ce_restore.h"
#include "hidl_recovery.h"

#include <android/log.h>
#include <dlfcn.h>
#include <linux/futex.h>
#include <math.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <thread>
#include <vector>

#include <aidl/android/hardware/audio/effect/IEffect.h>
#include <aidl/android/hardware/audio/effect/IFactory.h>

// The generated IEffect/IFactory sources also contain the service (Bn) side, which marks binders
// VINTF-stable through a platform-only libbinder_ndk symbol the NDK stubs do not export. Only the
// client side is used here, so this hidden stub only satisfies the link and is never called.
extern "C" __attribute__((weak, visibility("hidden"))) void AIBinder_markVintfStability(AIBinder*) {}

namespace port {
namespace {

using aidl::android::hardware::audio::effect::CommandId;
using aidl::android::hardware::audio::effect::IEffect;
using aidl::android::hardware::audio::effect::IFactory;
using aidl::android::hardware::audio::effect::Parameter;
using aidl::android::hardware::audio::effect::Spatializer;
using aidl::android::hardware::common::fmq::MQDescriptor;
using aidl::android::hardware::common::fmq::SynchronizedReadWrite;
using aidl::android::media::audio::common::AudioChannelLayout;
using aidl::android::media::audio::common::AudioConfig;
using aidl::android::media::audio::common::AudioDeviceDescription;
using aidl::android::media::audio::common::AudioDeviceType;
using aidl::android::media::audio::common::AudioFormatType;
using aidl::android::media::audio::common::AudioUuid;
using aidl::android::media::audio::common::HeadTracking;
using aidl::android::media::audio::common::PcmType;
using aidl::android::media::audio::common::Spatialization;

constexpr char kTag[] = "HyperPods-Audio";
constexpr char kFactory[] = "android.hardware.audio.effect.IFactory/default";
// V1 effects wait for kEventFlagNotEmpty (0x1); V2+ (reopen-capable) for kEventFlagDataMqNotEmpty.
constexpr uint32_t kWakeBits = 0x1 | (1u << 11);
constexpr float kScale = 8388608.0f;  // Q8.23
// Measured on stereo pink noise: rendered output is about 8.5 dB above the input.
constexpr float kOutputGain = 0.5f;
// AIDL frames are pipelined: each call submits the current frame and returns the previous one, which
// had a whole 10 ms AAC-ELD frame period to be processed, so the encoder rarely waits.
constexpr int kMaxConsecutiveFailures = 50;

// AOSP Spatializer type; the Dolby implementation registers with the same UUID.
AudioUuid dolbySpatializer() {
    AudioUuid u;
    u.timeLow = int32_t(0xccd4cf09);
    u.timeMid = 0xa79d;
    u.timeHiAndVersion = 0x46c2;
    u.clockSeq = 0x9aae;
    u.node = {0x06, 0xa1, 0x69, 0x8d, 0x6c, 0x8f};
    return u;
}

// Minimal SynchronizedReadWrite FMQ endpoint (grantors: read ptr, write ptr, data, event flag).
template <typename T>
class Queue {
public:
    ~Queue() {
        for (auto& m : maps_) munmap(m.first, m.second);
    }
    bool map(const MQDescriptor<T, SynchronizedReadWrite>& d) {
        if (d.grantors.size() < 3 || size_t(d.quantum) != sizeof(T)) return false;
        read_ = static_cast<std::atomic<uint64_t>*>(grantor(d, 0));
        write_ = static_cast<std::atomic<uint64_t>*>(grantor(d, 1));
        data_ = static_cast<uint8_t*>(grantor(d, 2));
        capacity_ = size_t(d.grantors[2].extent);
        if (d.grantors.size() > 3) flag_ = static_cast<std::atomic<uint32_t>*>(grantor(d, 3));
        return read_ && write_ && data_ && capacity_ > 0;
    }
    size_t readable() const {
        const uint64_t used = write_->load(std::memory_order_acquire) - read_->load(std::memory_order_relaxed);
        if (used > capacity_) return 0;
        return size_t(used) / sizeof(T);
    }
    size_t writable() const {
        const uint64_t used = write_->load(std::memory_order_relaxed) - read_->load(std::memory_order_acquire);
        if (used > capacity_) return 0;
        return (capacity_ - size_t(used)) / sizeof(T);
    }
    bool write(const T* items, size_t count) {
        if (count > writable()) return false;
        uint64_t w = write_->load(std::memory_order_relaxed);
        copyIn(size_t(w % capacity_), reinterpret_cast<const uint8_t*>(items), count * sizeof(T));
        write_->store(w + count * sizeof(T), std::memory_order_release);
        return true;
    }
    bool read(T* items, size_t count) {
        if (count > readable()) return false;
        uint64_t r = read_->load(std::memory_order_relaxed);
        copyOut(size_t(r % capacity_), reinterpret_cast<uint8_t*>(items), count * sizeof(T));
        read_->store(r + count * sizeof(T), std::memory_order_release);
        return true;
    }
    void drain() {
        read_->store(write_->load(std::memory_order_acquire), std::memory_order_release);
    }
    std::atomic<uint32_t>* flag() const { return flag_; }

private:
    void* grantor(const MQDescriptor<T, SynchronizedReadWrite>& d, size_t index) {
        const auto& g = d.grantors[index];
        if (g.fdIndex < 0 || size_t(g.fdIndex) >= d.handle.fds.size()) return nullptr;
        if (g.offset < 0 || g.extent <= 0) return nullptr;
        const int64_t page = sysconf(_SC_PAGESIZE);
        if (page <= 0) return nullptr;
        const int64_t base = (g.offset / page) * page;
        const int64_t delta = g.offset - base;
        if (delta < 0 || uint64_t(delta) + uint64_t(g.extent) > SIZE_MAX) return nullptr;
        const size_t length = size_t(delta + g.extent);
        void* p = mmap(nullptr, length, PROT_READ | PROT_WRITE, MAP_SHARED,
                       d.handle.fds[g.fdIndex].get(), base);
        if (p == MAP_FAILED) return nullptr;
        maps_.push_back({p, length});
        return static_cast<uint8_t*>(p) + delta;
    }
    void copyIn(size_t at, const uint8_t* src, size_t n) {
        const size_t first = n < capacity_ - at ? n : capacity_ - at;
        memcpy(data_ + at, src, first);
        memcpy(data_, src + first, n - first);
    }
    void copyOut(size_t at, uint8_t* dst, size_t n) {
        const size_t first = n < capacity_ - at ? n : capacity_ - at;
        memcpy(dst, data_ + at, first);
        memcpy(dst + first, data_, n - first);
    }
    std::vector<std::pair<void*, size_t>> maps_;
    std::atomic<uint64_t>* read_ = nullptr;
    std::atomic<uint64_t>* write_ = nullptr;
    uint8_t* data_ = nullptr;
    std::atomic<uint32_t>* flag_ = nullptr;
    size_t capacity_ = 0;
};

void wake(std::atomic<uint32_t>* word, uint32_t bits) {
    word->fetch_or(bits);
    syscall(__NR_futex, reinterpret_cast<uint32_t*>(word), FUTEX_WAKE_BITSET, INT32_MAX, nullptr,
            nullptr, bits);
}

std::shared_ptr<IFactory> factory() {
    using Check = AIBinder* (*)(const char*);
    static Check check = [] {
        void* lib = dlopen("libbinder_ndk.so", RTLD_NOW);
        return lib ? reinterpret_cast<Check>(dlsym(lib, "AServiceManager_checkService")) : nullptr;
    }();
    if (!check) return nullptr;
    ndk::SpAIBinder binder(check(kFactory));
    return binder.get() ? IFactory::fromBinder(binder) : nullptr;
}

AudioConfig stereo(uint32_t rate, size_t frames) {
    AudioConfig c;
    c.base.sampleRate = int32_t(rate);
    c.base.channelMask = AudioChannelLayout::make<AudioChannelLayout::layoutMask>(
        AudioChannelLayout::LAYOUT_STEREO);
    c.base.format.type = AudioFormatType::PCM;
    c.base.format.pcm = PcmType::FLOAT_32_BIT;
    c.frameCount = int64_t(frames);
    return c;
}

Parameter spatializer(Spatializer value) {
    return Parameter::make<Parameter::specific>(
        Parameter::Specific::make<Parameter::Specific::spatializer>(value));
}

int64_t elapsedRealtimeMs() {
    timespec now{};
    clock_gettime(CLOCK_BOOTTIME, &now);
    return now.tv_sec * INT64_C(1000) + now.tv_nsec / INT64_C(1000000);
}

}  // namespace

struct DolbyHalStage::Session {
    std::unique_ptr<DolbyHidl> hidl;
    std::shared_ptr<IFactory> factory;
    std::shared_ptr<IEffect> effect;
    Queue<IEffect::Status> status;
    Queue<float> input;
    Queue<float> output;
    std::vector<float> current, previous, result;
    size_t frames = 0;
    HidlTransition transition;
    CeRestore restore;
    HidlRecovery recovery;
    bool held = false;
    unsigned deferred = 0, recovered = 0, expired = 0, observed19 = 0;
    long maxSlice = 0;
    bool pending = false;  // a submitted frame whose result is not collected yet
    bool stale = false;    // the pending result belongs to a frame already passed through
    int failures = 0;
    unsigned processed = 0;
    uint32_t generation = 0;

    // Head pose goes through its own thread: setParameter is a blocking binder call.
    std::thread poser;
    std::condition_variable poseCv;
    bool quit = false;
    std::atomic<unsigned> poseSets{0}, poseFailures{0}, trackedSets{0};
    std::atomic<long> maxPoseUs{0};
    std::atomic<unsigned> maxAgeMs{0}, hostMs{0}, wakeUs{0};
    std::atomic<unsigned> hostMax{0}, wakeMax{0}, poseUs{0};
    struct Timing {
        int64_t sumUs = 0;
        unsigned over1 = 0, over3 = 0, over5 = 0, over10 = 0, over15 = 0;
        unsigned unclaimed = 0, busy = 0, stale = 0, bypass = 0;
    } timing;
    int64_t nextRetry = 0;

    // Diagnostics, reported every kReportFrames frames.
    unsigned windowFrames = 0, writeFull = 0, timeouts = 0, badStatus = 0, clipped = 0;
    long maxWaitUs = 0;
    float peak = 0;
};

namespace {
long elapsedUs(const timespec& a) {
    timespec b;
    clock_gettime(CLOCK_MONOTONIC, &b);
    return (b.tv_sec - a.tv_sec) * 1000000L + (b.tv_nsec - a.tv_nsec) / 1000;
}
}  // namespace

DolbyHalStage::DolbyHalStage() = default;
DolbyHalStage::~DolbyHalStage() { stop(); }

void DolbyHalStage::set_enabled(bool enabled) {
    if (enabled_.exchange(enabled) != enabled) {
        if (enabled) active_ms_.store(elapsedRealtimeMs());
        generation_.fetch_add(1);
    }
}

void DolbyHalStage::set_system_spatializer(bool active) {
    if (system_spatializer_.exchange(active) != active) {
        if (!active && enabled_.load()) active_ms_.store(elapsedRealtimeMs());
        generation_.fetch_add(1);
        __android_log_print(ANDROID_LOG_WARN, kTag, "stage=dolby event=system_spatializer active=%d",
                            active ? 1 : 0);
    }
}

void DolbyHalStage::reset() {
    generation_.fetch_add(1, std::memory_order_acq_rel);
}

void DolbyHalStage::set_pose(const std::array<float, 3>& radians, int64_t captured_ms) {
    if (!std::isfinite(radians[0]) || !std::isfinite(radians[1]) || !std::isfinite(radians[2])) return;
    std::lock_guard<std::mutex> lock(pose_mutex_);
    pose_ = radians;
    captured_ms_ = captured_ms;
    received_us_ = DolbyHidl::nowUs();
    ++pose_sequence_;
    if (captured_ms == 0) last_pose_applied_ms_.store(0);
    if (active_pose_cv_) active_pose_cv_->notify_one();
}

bool DolbyHalStage::rendering() const {
    const int64_t last = last_rendered_ms_.load();
    return ready() && enabled_.load() && !system_spatializer_.load() &&
        last > 0 && last >= active_ms_.load() && elapsedRealtimeMs() - last < 1000;
}

bool DolbyHalStage::tracking() const {
    const int64_t last = last_pose_applied_ms_.load();
    return ready() && enabled_.load() && !system_spatializer_.load() &&
        last > 0 && elapsedRealtimeMs() - last < 800;
}

bool DolbyHalStage::start(uint32_t sample_rate, size_t frames) {
    stop();
    auto s = std::make_unique<Session>();
    s->factory = factory();
    if (!s->factory) {
        s->hidl = std::make_unique<DolbyHidl>();
        if (sample_rate != 48000 || frames != 480 || !s->hidl->start()) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "stage=dolby event=no_factory_or_hidl_failed");
            return false;
        }
        // Verify one actual silent frame before advertising DOLBY_READY.
        float silent[960]{};
        if (!s->hidl->submit(silent)) return false;
        s->hidl->waitUntil(DolbyHidl::nowUs() + 30000);
        if (!s->hidl->take(silent)) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "stage=hidl event=silence_failed");
            return false;
        }
    } else {
        auto st = s->factory->createEffect(dolbySpatializer(), &s->effect);
        if (!st.isOk() || !s->effect) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "stage=dolby event=create_failed %s",
                                st.getDescription().c_str());
            return false;
        }
        Parameter::Common common;
        common.session = 0;
        common.ioHandle = 0;
        common.input = stereo(sample_rate, frames);
        common.output = stereo(sample_rate, frames);
        IEffect::OpenEffectReturn ret;
        st = s->effect->open(common, std::nullopt, &ret);
        if (!st.isOk() || !s->status.map(ret.statusMQ) || !s->input.map(ret.inputDataMQ) ||
            !s->output.map(ret.outputDataMQ) || !s->status.flag()) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "stage=dolby event=open_failed %s",
                                st.getDescription().c_str());
            if (st.isOk()) s->effect->close();
            s->factory->destroyEffect(s->effect);
            return false;
        }
        // The effect must know it renders for Bluetooth A2DP: it then loads the headphone tuning and
        // honors head tracking (for the speaker it uses a downmix matrix instead).
        AudioDeviceDescription device;
        device.type = AudioDeviceType::OUT_DEVICE;
        device.connection = AudioDeviceDescription::CONNECTION_BT_A2DP;
        const auto configure = [&](const Parameter& parameter) {
            auto result = s->effect->setParameter(parameter);
            if (!result.isOk()) __android_log_print(ANDROID_LOG_WARN, kTag,
                "stage=dolby event=parameter_failed %s", result.getDescription().c_str());
            return result.isOk();
        };
        if (!configure(Parameter::make<Parameter::deviceDescription>(
                std::vector<AudioDeviceDescription>{device})) ||
            !configure(spatializer(Spatializer::make<Spatializer::spatializationLevel>(
                Spatialization::Level::MULTICHANNEL))) ||
            !configure(spatializer(Spatializer::make<Spatializer::spatializationMode>(
                Spatialization::Mode::BINAURAL))) ||
            !configure(spatializer(Spatializer::make<Spatializer::headTrackingConnectionMode>(
                HeadTracking::ConnectionMode::FRAMEWORK_PROCESSED))) ||
            !configure(spatializer(Spatializer::make<Spatializer::headTrackingMode>(
                HeadTracking::Mode::RELATIVE_WORLD)))) {
            s->effect->close();
            s->factory->destroyEffect(s->effect);
            return false;
        }
        st = s->effect->command(CommandId::START);
        if (!st.isOk()) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "stage=dolby event=start_failed %s",
                                st.getDescription().c_str());
            s->effect->close();
            s->factory->destroyEffect(s->effect);
            return false;
        }
    }
    s->frames = frames;
    s->current.assign(frames * 2, 0.0f);
    s->previous.assign(frames * 2, 0.0f);
    s->result.assign(frames * 2, 0.0f);

    const char* mode = s->hidl ? "hidl7" : "aidl";
    Session* raw = s.get();
    s->poser = std::thread([this, raw] {
        if (raw->hidl) DolbyHidl::attachPoseThread();
        std::array<float, 3> sent{NAN, NAN, NAN};
        uint64_t consumed = 0;
        std::unique_lock<std::mutex> lock(pose_mutex_);
        while (!raw->quit) {
            // Producer and predicate share a lock. If Binder was busy, consume
            // the latest sample immediately instead of waiting for another one.
            raw->poseCv.wait_for(lock, std::chrono::milliseconds(20), [&] {
                return raw->quit || pose_sequence_ != consumed;
            });
            if (raw->quit) break;
            consumed = pose_sequence_;
            std::array<float, 3> pose{};
            int64_t captured = 0;
            const int64_t age = elapsedRealtimeMs() - captured_ms_;
            if (ready() && enabled_.load() && !system_spatializer_.load() &&
                    captured_ms_ > 0 && age >= 0 && age <= 800) {
                pose = pose_;
                captured = captured_ms_;
            }
            const unsigned wake = captured ? unsigned(DolbyHidl::nowUs() - received_us_) : 0;
            const unsigned host = captured && age > wake / 1000 ? unsigned(age - wake / 1000) : 0;
            if (fabsf(pose[0] - sent[0]) < 0.002f && fabsf(pose[1] - sent[1]) < 0.002f &&
                    fabsf(pose[2] - sent[2]) < 0.002f) {
                last_pose_applied_ms_.store(captured);
                continue;
            }
            lock.unlock();
            timespec t0;
            clock_gettime(CLOCK_MONOTONIC, &t0);
            HeadTracking::SensorData data = HeadTracking::SensorData::make<
                HeadTracking::SensorData::headToStage>(std::array<float, 6>{
                    0, 0, 0, pose[0], pose[1], pose[2]});
            if (raw->hidl ? raw->hidl->pose(pose[0],pose[1],pose[2]) :
                raw->effect->setParameter(spatializer(
                    Spatializer::make<Spatializer::headTrackingSensorData>(data))).isOk()) {
                raw->poseSets++;
                if (captured) {
                    raw->hostMs += host;
                    raw->wakeUs += wake;
                    if (host > raw->hostMax.load()) raw->hostMax = host;
                    if (wake > raw->wakeMax.load()) raw->wakeMax = wake;
                    raw->poseUs += unsigned(elapsedUs(t0));
                }
                if (captured) {
                    const unsigned age = unsigned(elapsedRealtimeMs() - captured);
                    if (age > raw->maxAgeMs.load()) raw->maxAgeMs = age;
                }
                if (captured > 0) raw->trackedSets++;
                sent = pose;
                last_pose_applied_ms_.store(captured);
            } else {
                raw->poseFailures++;
            }
            const long us = elapsedUs(t0);
            if (us > raw->maxPoseUs.load()) raw->maxPoseUs = us;
            lock.lock();
        }
    });

    {
        std::lock_guard<std::mutex> lock(mutex_);
        hidl_active_.store(bool(s->hidl));
        session_ = std::move(s);
        ready_.store(true, std::memory_order_release);
    }
    {
        std::lock_guard<std::mutex> pose_lock(pose_mutex_);
        active_pose_cv_ = &raw->poseCv;
    }
    __android_log_print(ANDROID_LOG_WARN, kTag, "stage=dolby event=started rate=%u frames=%zu mode=%s",
                        sample_rate, frames, mode);
    return true;
}

void DolbyHalStage::stop() {
    std::unique_ptr<Session> s;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        hidl_active_.store(false);
        s = std::move(session_);
        ready_.store(false, std::memory_order_release);
        last_rendered_ms_.store(0);
    }
    if (!s) return;
    {
        std::lock_guard<std::mutex> pose_lock(pose_mutex_);
        if (active_pose_cv_ == &s->poseCv) active_pose_cv_ = nullptr;
        s->quit = true;
    }
    s->poseCv.notify_all();
    if (s->poser.joinable()) s->poser.join();
    last_pose_applied_ms_.store(0);
    if (s->effect) {
        s->effect->command(CommandId::STOP);
        s->effect->close();
        s->factory->destroyEffect(s->effect);
    }
    __android_log_print(ANDROID_LOG_WARN, kTag, "stage=dolby event=stopped processed=%u",
                        s->processed);
}

void DolbyHalStage::process(int32_t* pcm, size_t frames) {
    (void)render(pcm,frames,false,false);
}

bool DolbyHalStage::processEld(int32_t* pcm, size_t frames, bool resume) {
    return render(pcm,frames,true,resume);
}

bool DolbyHalStage::render(int32_t* pcm, size_t frames, bool allow, bool resume) {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock() || !session_ || !enabled_.load() || system_spatializer_.load()) return true;
    Session& s = *session_;
    // Keep the original AIDL failure limit. HIDL can retry after a stalled request drains.
    if (frames != s.frames || (!s.hidl && s.failures >= kMaxConsecutiveFailures)) return true;
    const size_t samples = frames * 2;
    const uint32_t generation = generation_.load();
    if (s.generation != generation) {
        s.generation = generation;
        s.nextRetry = 0;
        s.transition = {};
        s.restore.reset();
        s.held = false;
        s.stale = s.pending;
        std::fill(s.previous.begin(), s.previous.end(), 0.0f);
    }
    for (size_t i = 0; i < samples; ++i) s.current[i] = pcm[i] / kScale;

    bool processed = false;
    if (s.hidl) {
        const int64_t start = DolbyHidl::nowUs();
        auto& tm = s.timing;
        const bool continuing = allow && resume && s.pending && s.held;
        s.held = false;
        bool submitted = continuing;
        if (!continuing) {
            // Discard only an orphaned result after reset, expiry or mode change.
            if (s.pending && s.hidl->waitUntil(start + 900)) {
                if (!s.hidl->take(s.result.data())) ++s.badStatus;
                s.pending = false;
                ++tm.stale;
            }
            if (s.pending || start < s.nextRetry) {
                ++tm.bypass;
            } else if (!s.hidl->submit(s.current.data())) {
                ++s.writeFull;
            } else {
                s.pending = submitted = true;
            }
        }
        if (submitted) {
            auto status = s.recovery.collect(*s.hidl, start, continuing, allow,
                                             tm.unclaimed, tm.busy);
            if (status == HidlRecovery::Result::deferred) {
                s.held = true;
                if (!continuing) ++s.deferred;
                s.maxSlice = std::max(s.maxSlice, long(DolbyHidl::nowUs()-start));
                return false;
            }
            if (status == HidlRecovery::Result::ready) {
                processed = s.hidl->take(s.result.data());
                s.pending = false;
                if (!processed) ++s.badStatus;
                if (continuing && processed) ++s.recovered;
            } else {
                ++s.timeouts;
                if (continuing) ++s.expired;
            }
        }
        const auto finish = DolbyHidl::nowUs();
        s.maxSlice = std::max(s.maxSlice, long(finish-start));
        const long us = finish - (continuing ? s.recovery.started : start);
        if (us >= 19000) ++s.observed19;
        tm.sumUs += us;
        tm.over1 += us > 1000;
        tm.over3 += us > 3000;
        tm.over5 += us > 5000;
        tm.over10 += us > 10000;
        tm.over15 += us > 15000;
        s.maxWaitUs = std::max(s.maxWaitUs, us);
    } else {
        // Unchanged AIDL one-frame pipeline.
        if (s.pending) {
            IEffect::Status status{};
            if (!s.status.readable()) {
                timespec wait_start{};
                clock_gettime(CLOCK_MONOTONIC, &wait_start);
                constexpr timespec step{0, 100000};
                while (!s.status.readable() && elapsedUs(wait_start) < 5000)
                    nanosleep(&step, nullptr);
                s.maxWaitUs = std::max(s.maxWaitUs, elapsedUs(wait_start));
            }
            if (s.status.readable() && s.status.read(&status, 1)) {
                s.pending = false;
                const bool good = status.status == 0 && size_t(status.fmqProduced) == samples &&
                                  s.output.read(s.result.data(), samples);
                if (!good) {
                    ++s.badStatus;
                    s.output.drain();
                }
                processed = good && !s.stale;
                s.stale = false;
            } else {
                ++s.timeouts;
                s.stale = true;
            }
        }
        if (!s.pending) {
            if (s.input.write(s.current.data(), samples)) {
                wake(s.status.flag(), kWakeBits);
                s.pending = true;
            } else {
                ++s.writeFull;
            }
        }
    }

    auto toQ823 = [](float v) -> int32_t {
        if (!std::isfinite(v)) return 0;
        return v >= 8388607.0f ? 8388607 : v <= -8388608.0f ? -8388608 : int32_t(v);
    };

    // Match dry audio to the timestamp and gain of the corresponding render.
    if (processed) {
        s.failures = 0;
        last_rendered_ms_.store(elapsedRealtimeMs());
        for (size_t i = 0; i < samples; ++i) {
            const float out = s.result[i] * kOutputGain;
            const float mag = fabsf(out);
            if (mag > s.peak) s.peak = mag;
            if (mag >= 1.0f) s.clipped++;
            pcm[i] = toQ823(out * kScale);
        }
        s.processed++;
    } else {
        if (++s.failures >= kMaxConsecutiveFailures) {
            if (s.hidl) {
                s.nextRetry = DolbyHidl::nowUs() + 100000;
                s.failures = 0;
            } else {
                ready_.store(false, std::memory_order_release);
            }
        }
        const auto& dry = s.hidl ? s.current : s.previous;
        for (size_t i = 0; i < samples; ++i)
            pcm[i] = toQ823(dry[i] * (s.hidl ? kOutputGain : 1.0f) * kScale);
    }
    if (s.hidl) {
        s.transition.bridge(pcm, frames, processed);
        // Only XL's HIDL7 AAC-ELD output. Apply once, after deferred blocks have returned.
        if (allow && ce_restore_.load()) s.restore.apply(pcm, frames);
        else s.restore.reset();
    }
    else s.previous.swap(s.current);
    if (++s.windowFrames >= 500) {
        // Copy scalar values only. No logging or formatting while holding the render lock.
        const auto stats = [frames=s.windowFrames, processed=s.processed, timeouts=s.timeouts,
                bad=s.badStatus, full=s.writeFull, clipped=s.clipped, wait=s.maxWaitUs, peak=s.peak,
                poses=s.poseSets.exchange(0), tracked=s.trackedSets.exchange(0),
                errors=s.poseFailures.exchange(0), poseMax=s.maxPoseUs.exchange(0),
                age=s.maxAgeMs.exchange(0)] {
            __android_log_print(ANDROID_LOG_WARN, kTag,
                "stage=dolby event=stats frames=%u processed=%u timeouts=%u bad=%u full=%u clipped=%u maxWaitUs=%ld peak=%.3f poses=%u tracked=%u poseFailures=%u maxPoseUs=%ld maxAgeMs=%u",
                frames, processed, timeouts, bad, full, clipped, wait, peak, poses, tracked,
                errors, poseMax, age);
        };
        if (s.hidl && allow) audioReports.post(stats);
        else stats();
        if (s.hidl) {
            const auto timing = [t=s.timing, host=s.hostMs.exchange(0), wake=s.wakeUs.exchange(0),
                    call=s.poseUs.exchange(0), hostMax=s.hostMax.exchange(0), wakeMax=s.wakeMax.exchange(0),
                    deferred=s.deferred, recovered=s.recovered, expired=s.expired,
                    observed=s.observed19, slice=s.maxSlice] {
                __android_log_print(ANDROID_LOG_WARN, kTag,
                    "stage=hidl event=timing totalUs=%lld gt1=%u gt3=%u gt5=%u gt10=%u gt15=%u "
                    "unclaimed5=%u busy5=%u stale=%u bypass=%u hostMs=%u wakeUs=%u callUs=%u "
                    "hostMaxMs=%u wakeMaxUs=%u",
                    (long long)t.sumUs, t.over1, t.over3, t.over5, t.over10, t.over15,
                    t.unclaimed, t.busy, t.stale, t.bypass, host, wake, call, hostMax, wakeMax);
                __android_log_print(ANDROID_LOG_WARN, kTag,
                    "stage=hidl event=recovery deferred=%u recovered=%u expired=%u observed19=%u maxSliceUs=%ld",
                    deferred, recovered, expired, observed, slice);
            };
            if (allow) audioReports.post(timing);
            else timing();
            s.deferred = s.recovered = s.expired = s.observed19 = 0;
            s.maxSlice = 0;
            s.timing = {};
        }
        s.windowFrames = 0;
        s.timeouts = 0;
        s.badStatus = 0;
        s.writeFull = 0;
        s.clipped = 0;
        s.maxWaitUs = 0;
        s.peak = 0;
    }
    return true;
}

}  // namespace port
