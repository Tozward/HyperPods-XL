#pragma once
#include <android/sharedmem.h>
#include <android/log.h>
#include <jni.h>
#include <linux/futex.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/system_properties.h>
#include <unistd.h>
#include <atomic>
#include <cerrno>
#include <ctime>
#include <cmath>
#include <cstring>
#include <mutex>

// Android audio.effect@7.0 uses separate PCM memories plus one synchronized
// Result queue. Only configuration and the pose worker cross the Java boundary.
namespace port {
class DolbyHidl {
    static constexpr size_t kSamples = 480 * 2;
    static constexpr size_t kBytes = kSamples * sizeof(float);
    struct Memory {
        void* p = MAP_FAILED;
        size_t size = 0;
        int fd = -1;
        bool map(int descriptor, size_t bytes) {
            fd = descriptor;
            size = bytes;
            if (fd < 0) return false;
            p = mmap(nullptr, bytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
            return p != MAP_FAILED;
        }
        ~Memory() {
            if (p != MAP_FAILED) munmap(p, size);
            if (fd >= 0) ::close(fd);
        }
    } input_, output_, status_;
    static inline JavaVM* vm_ = nullptr;
    static inline std::atomic<jclass> clazz_{nullptr};
    static inline std::once_flag once_;
    struct Env {
        JNIEnv* e = nullptr;
        bool attached = false;
        Env() {
            if (!vm_) return;
            if (vm_->GetEnv(reinterpret_cast<void**>(&e), JNI_VERSION_1_6) == JNI_EDETACHED)
                attached = vm_->AttachCurrentThread(&e, nullptr) == JNI_OK;
        }
        ~Env() { if (attached) vm_->DetachCurrentThread(); }
        bool failed() {
            if (!e || !e->ExceptionCheck()) return !e;
            e->ExceptionClear();
            return true;
        }
    };
    jobject control_ = nullptr;
    jmethodID pose_ = nullptr, close_ = nullptr;
    std::atomic<uint64_t> *read_ = nullptr, *write_ = nullptr;
    std::atomic<uint32_t>* flags_ = nullptr;
    int32_t* result_ = nullptr;
    bool configure(int* meta) {
        // Single Result, four grantors (read/write counters, data, event).
        const int fd = meta[0];
        constexpr int sizes[] = {8, 8, 4, 4};
        int end = 0;
        for (int i = 0; i < 4; ++i) {
            int at = meta[1+2*i];
            if (at < end || at > 65528 || at % sizes[i] || meta[2+2*i] != sizes[i]) {
                ::close(fd);
                return false;
            }
            end = at + sizes[i];
        }
        if (ASharedMemory_getSize(fd) < static_cast<size_t>(end)) {
            ::close(fd);
            return false;
        }
        if (!status_.map(fd, end)) return false;
        auto* b = static_cast<unsigned char*>(status_.p);
        read_ = reinterpret_cast<std::atomic<uint64_t>*>(b+meta[1]);
        write_ = reinterpret_cast<std::atomic<uint64_t>*>(b+meta[3]);
        result_ = reinterpret_cast<int32_t*>(b+meta[5]);
        flags_ = reinterpret_cast<std::atomic<uint32_t>*>(b+meta[7]);
        return read_->load() == write_->load();
    }
public:
    // Called by setTarget while the module's class loader is current.
    static void bind(JNIEnv* e) {
        std::call_once(once_,[e] {
            char model[PROP_VALUE_MAX]{};
            __system_property_get("ro.product.device", model);
            if (strcmp(model,"shennong") || e->GetJavaVM(&vm_) != JNI_OK) return;
            auto cl = e->FindClass("io/github/leset0ng/hyperpodsxl/hook/DolbyHidl");
            if (cl) {
                clazz_.store(static_cast<jclass>(e->NewGlobalRef(cl)), std::memory_order_release);
                e->DeleteLocalRef(cl);
            }
            if (e->ExceptionCheck()) e->ExceptionClear();
        });
    }
    bool start() {
        jclass cl = clazz_.load(std::memory_order_acquire);
        if (!cl) return false;
        Env env;
        JNIEnv* e = env.e;
        if (!e) return false;
        auto init = e->GetMethodID(cl,"<init>","()V");
        if (env.failed() || !init) return false;
        auto start = e->GetMethodID(cl,"start","(II)[I");
        if (env.failed() || !start) return false;
        pose_ = e->GetMethodID(cl,"pose","(FFF)Z");
        if (env.failed() || !pose_) return false;
        close_ = e->GetMethodID(cl,"close","()V");
        if (env.failed() || !close_) return false;
        if (!input_.map(ASharedMemory_create("xl-input", kBytes),kBytes) ||
            !output_.map(ASharedMemory_create("xl-output", kBytes),kBytes)) return false;
        jobject instance = e->NewObject(cl,init);
        if (env.failed() || !instance) return false;
        control_ = e->NewGlobalRef(instance);
        e->DeleteLocalRef(instance);
        if (env.failed() || !control_) return false;
        auto info = static_cast<jintArray>(e->CallObjectMethod(control_,start,input_.fd,output_.fd));
        if (env.failed() || !info) return false;
        int meta[9]{};
        bool valid = e->GetArrayLength(info)==9;
        if (valid) e->GetIntArrayRegion(info,0,9,meta);
        e->DeleteLocalRef(info);
        if (env.failed() || !valid) return false;
        return configure(meta);
    }
    ~DolbyHidl() {
        if (!control_) return;
        Env env;
        if (env.e) {
            env.e->CallVoidMethod(control_,close_);
            env.failed();
            env.e->DeleteGlobalRef(control_);
        }
    }
    bool pose(float x, float y, float z) {
        Env env;
        if (!env.e) return false;
        bool ok = env.e->CallBooleanMethod(control_,pose_,x,y,z);
        return !env.failed() && ok;
    }
    static void attachPoseThread() {
        // Keep a native worker attached for its own lifetime, not once per update.
        static thread_local Env thread;
        (void)thread;
    }
    bool submit(const float* input) {
        if (read_->load(std::memory_order_relaxed) != write_->load(std::memory_order_acquire)) return false;
        memcpy(input_.p,input,kBytes);
        memset(output_.p,0,kBytes);
        constexpr uint32_t request = 2;
        flags_->fetch_or(request,std::memory_order_release);
        syscall(__NR_futex,flags_,FUTEX_WAKE_BITSET,INT32_MAX,nullptr,nullptr,request);
        return true;
    }
    // Absolute CLOCK_MONOTONIC deadline; recheck on racing request clear or signal.
    // Never clear the HAL request bit here. Only take() consumes DONE.
    static int64_t nowUs() {
        timespec t{};
        clock_gettime(CLOCK_MONOTONIC, &t);
        return t.tv_sec * INT64_C(1000000) + t.tv_nsec / 1000;
    }
    uint32_t state() const { return flags_->load(std::memory_order_acquire); }
    bool waitUntil(int64_t until) const {
        const timespec deadline{until / 1000000, (until % 1000000) * 1000};
        for (;;) {
            const uint32_t v = state();
            if (v & 1u) return true;
            if (nowUs() >= until) return available();
            if (syscall(__NR_futex,flags_,FUTEX_WAIT_BITSET,v,&deadline,nullptr,1u) < 0 &&
                    errno != EINTR && errno != EAGAIN) return available();
        }
    }
    bool available() const { return (flags_->load(std::memory_order_acquire) & 1u) != 0; }
    bool take(float* out) {
        if (!(flags_->fetch_and(~1u,std::memory_order_acquire) & 1u)) return false;
        uint64_t pos=read_->load(std::memory_order_relaxed);
        if (write_->load(std::memory_order_acquire)-pos != 4) return false;
        int32_t status = *result_;
        if (status == 0) memcpy(out,output_.p,kBytes);
        read_->store(pos+4,std::memory_order_release);
        return status == 0;
    }
};
}
