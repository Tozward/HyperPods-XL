package io.github.leset0ng.hyperpodsxl.hook;

final class BluetoothAudioNative {
    static final int ENCODER_READY = 1;
    static final int DOLBY_READY = 2;
    static final int RENDERING = 4;
    static final int TRACKING = 8;
    static final int ENCODER_USED = 16;

    private BluetoothAudioNative() {}

    static void load() { System.loadLibrary("hyperpods_audio"); }

    static native boolean installed();
    static native int status();
    static native void retirePeerStream();
    static native void setTarget(long address);
    static native void setCeRestore(boolean requested);
    static native void setEnabled(boolean enabled);
    static native void setSystemSpatializer(boolean active);
    static native void setPose(float x, float y, float z, long captured);
    static native boolean vendorSpoofInstalled();
    static native void setVendorSpoofEnabled(boolean enabled);

    static void resetPose() { setPose(0, 0, 0, 0); }
}
