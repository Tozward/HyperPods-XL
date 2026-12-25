#pragma once
#include <array>
#include <atomic>
#include <bit>
#include <cstddef>
#include <cstring>
#include <pthread.h>
#include <semaphore>
#include <sched.h>
#include <type_traits>
#ifdef __ANDROID__
#include <sys/resource.h>
#include <unistd.h>
#endif

namespace port {
// One A2DP worker publishes complete, self-contained numeric snapshots.
// No formatting, heap allocation, file access, locks or waiting on the producer.
// A slow logger loses reports only. Start/stop run with the producer drained.
class AudioReports {
    static constexpr unsigned count = 16;
    struct Slot {
        std::byte data[320];
        void (*run)(const std::byte*);
    };
    Slot slots[count]{};
    static_assert(std::atomic<unsigned>::is_always_lock_free);
    alignas(64) std::atomic<unsigned> write{0};
    alignas(64) std::atomic<unsigned> read{0};
    std::atomic<bool> quit{false};
    pthread_t thread{};
    std::counting_semaphore<32> ready{0};
    bool running = false;
    unsigned dropped = 0;
    void consumeOne() {
        auto index = read.load(std::memory_order_relaxed);
        if (index != write.load(std::memory_order_acquire)) {
            auto& s = slots[index % count];
            s.run(s.data);
            read.store(++index, std::memory_order_release);
        }
    }
    static void* consume(void* p) {
        auto& reports = *static_cast<AudioReports*>(p);
#ifdef __ANDROID__
        pthread_setname_np(pthread_self(), "XL-audio-stats");
        sched_param param{};
        if (pthread_setschedparam(pthread_self(), SCHED_OTHER, &param) &&
            sched_getscheduler(0) != SCHED_OTHER) {
            while (!reports.quit.load(std::memory_order_acquire)) reports.ready.acquire();
            return nullptr;
        }
        setpriority(PRIO_PROCESS, gettid(), 5);
#endif
        for (;;) {
            reports.ready.acquire();
            if (reports.quit.load(std::memory_order_acquire) &&
                reports.read.load() == reports.write.load()) break;
            reports.consumeOne();
        }
        return nullptr;
    }
public:
    bool start() {
        if (running) return true;
        write.store(0); read.store(0); quit.store(false); dropped = 0;
        if (pthread_create(&thread, nullptr, consume, this)) {
            return false;
        }
        running = true;
        return true;
    }
    void stop() {
        if (!running) return;
        running = false;
        quit.store(true, std::memory_order_release);
        ready.release();
        pthread_join(thread, nullptr);
        while (ready.try_acquire()) {}
    }
    unsigned losses() const { return dropped; }
    template<class F>
    bool post(const F& report) {
        static_assert(std::is_trivially_copyable_v<F> && sizeof(F) <= sizeof(Slot::data));
        if (!running) return false;
        const auto index = write.load(std::memory_order_relaxed);
        if (index - read.load(std::memory_order_acquire) >= count) {
            ++dropped;
            return false;
        }
        auto& s = slots[index % count];
        std::memcpy(s.data, &report, sizeof(F));
        s.run = [](const std::byte* payload) {
            std::array<std::byte, sizeof(F)> bytes;
            std::memcpy(bytes.data(), payload, bytes.size());
            std::bit_cast<F>(bytes)();
        };
        write.store(index + 1, std::memory_order_release);
        ready.release();
        return true;
    }
};
inline AudioReports audioReports;
} // namespace port
