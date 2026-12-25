#include <jni.h>
#include <android/log.h>
#include <sys/system_properties.h>
#include <cstring>

#include "aeld_codec.h"
#include "port_api.h"
#include "dolby_hidl.h"

void port_codecs(const port::CodecPlugin* const** codecs, size_t* count) {
    static const port::CodecPlugin* plugins[] = {aeld::plugin()};
    *codecs = plugins;
    *count = 1;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_leset0ng_hyperpodsxl_hook_BluetoothAudioNative_installed(JNIEnv*, jclass) {
    return port::installed();
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_leset0ng_hyperpodsxl_hook_BluetoothAudioNative_retirePeerStream(JNIEnv*, jclass) {
    aeld::retire_for_peer();
}

// Called from the route/configuration path, never from the encoder thread.
extern "C" JNIEXPORT void JNICALL
Java_io_github_leset0ng_hyperpodsxl_hook_BluetoothAudioNative_setCeRestore(JNIEnv*, jclass, jboolean requested) {
    char ce[PROP_VALUE_MAX]{}, absDisabled[PROP_VALUE_MAX]{};
    __system_property_get("sys.audio.ceregion", ce);
    __system_property_get("persist.bluetooth.disableabsvol", absDisabled);
    const bool active = std::strcmp(ce, "true") == 0;
    const bool blocked = absDisabled[0] && std::strcmp(absDisabled, "false") && std::strcmp(absDisabled, "0");
    const bool enabled = requested && active && !blocked;
    port::spatial().set_ce_restore(enabled);
    static std::atomic<int> last{-1};
    const int next = (requested << 2) | (active << 1) | enabled;
    if (last.exchange(next) != next)
        __android_log_print(ANDROID_LOG_WARN, "HyperPods-Audio",
            "stage=ce event=gate requested=%d ce=%d enabled=%d", requested, active, enabled);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_leset0ng_hyperpodsxl_hook_BluetoothAudioNative_status(JNIEnv*, jclass) {
    return (aeld::encoder_ready() ? 1 : 0) |
        (port::spatial().ready() ? 2 : 0) |
        (port::spatial().rendering() ? 4 : 0) |
        (port::spatial().tracking() ? 8 : 0) |
        (aeld::encoder_used() ? 16 : 0);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_leset0ng_hyperpodsxl_hook_BluetoothAudioNative_setTarget(JNIEnv* env, jclass, jlong address) {
    if (address) port::DolbyHidl::bind(env);
    port::set_target(static_cast<uint64_t>(address));
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_leset0ng_hyperpodsxl_hook_BluetoothAudioNative_setEnabled(JNIEnv*, jclass, jboolean enabled) {
    port::spatial().set_enabled(enabled);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_leset0ng_hyperpodsxl_hook_BluetoothAudioNative_setSystemSpatializer(JNIEnv*, jclass, jboolean active) {
    port::spatial().set_system_spatializer(active);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_leset0ng_hyperpodsxl_hook_BluetoothAudioNative_setPose(JNIEnv*, jclass, jfloat x, jfloat y,
                                                        jfloat z, jlong captured) {
    port::spatial().set_pose({x, y, z}, captured);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_leset0ng_hyperpodsxl_hook_BluetoothAudioNative_vendorSpoofInstalled(JNIEnv*, jclass) {
    return port::vendor_spoof_installed();
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_leset0ng_hyperpodsxl_hook_BluetoothAudioNative_setVendorSpoofEnabled(JNIEnv*, jclass,
                                                                      jboolean enabled) {
    port::set_vendor_spoof_enabled(enabled);
}
