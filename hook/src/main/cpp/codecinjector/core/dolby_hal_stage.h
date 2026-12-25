#pragma once

#include <stddef.h>
#include <stdint.h>

#include <array>
#include <atomic>
#include <condition_variable>
#include <memory>
#include <mutex>

namespace port {

// Binaural rendering before AAC-ELD encoding with the device's own Dolby Spatializer, used as a
// client of the AIDL or HIDL 7.0 audio effect HAL (the effect runs in the audio HAL process, as it does for
// the system Spatializer). One FMQ round trip per encoder frame; a frame that cannot be processed
// passes through unchanged.
class DolbyHalStage {
public:
    DolbyHalStage();
    ~DolbyHalStage();

    // Creates and starts the effect for one encoder session.
    bool start(uint32_t sample_rate, size_t frames);
    void stop();
    void reset();
    // In-place on interleaved stereo Q8.23 samples.
    void process(int32_t* pcm, size_t frames);

    // false retains this exact block for a subsequent A2DP callback.
    bool processEld(int32_t* pcm, size_t frames, bool resume);

    void set_ce_restore(bool enabled) { ce_restore_.store(enabled); }
    void set_enabled(bool enabled);
    void set_system_spatializer(bool active);
    void set_pose(const std::array<float, 3>& radians, int64_t captured_ms);
    bool ready() const { return ready_.load(std::memory_order_acquire); }
    bool uses_hidl() const { return hidl_active_.load(); }
    bool uses_system_spatializer() const { return system_spatializer_.load(); }
    bool rendering() const;
    bool tracking() const;

private:
    bool render(int32_t*, size_t, bool, bool);
    struct Session;
    std::mutex mutex_;
    std::unique_ptr<Session> session_;
    std::atomic<bool> ce_restore_{false};
    std::atomic<bool> enabled_{false};
    std::atomic<bool> system_spatializer_{false};
    std::atomic<bool> hidl_active_{false};
    std::atomic<bool> ready_{false};
    std::atomic<uint32_t> generation_{0};
    std::atomic<int64_t> active_ms_{0};
    std::atomic<int64_t> last_rendered_ms_{0};
    std::atomic<int64_t> last_pose_applied_ms_{0};
    std::mutex pose_mutex_;
    std::array<float, 3> pose_{};
    int64_t captured_ms_ = 0, received_us_ = 0;
    uint64_t pose_sequence_ = 0;
    std::condition_variable* active_pose_cv_ = nullptr;
};

}  // namespace port
