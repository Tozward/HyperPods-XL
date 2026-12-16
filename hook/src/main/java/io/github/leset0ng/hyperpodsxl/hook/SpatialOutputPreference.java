package io.github.leset0ng.hyperpodsxl.hook;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.Spatializer;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.List;

/** Hidden Spatializer calls for the A2DP device preference. */
final class SpatialOutputPreference {
    private static final int ROLE_OUTPUT = 2;
    static final AudioAttributes MEDIA = new AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).build();
    final Class<?> attributesClass;

    SpatialOutputPreference() throws ClassNotFoundException {
        attributesClass = Class.forName("android.media.AudioDeviceAttributes");
    }

    Object a2dpDevice(String address) throws ReflectiveOperationException {
        return attributesClass.getConstructor(int.class, int.class, String.class)
            .newInstance(ROLE_OUTPUT, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, address);
    }

    boolean isEnabled(Spatializer spatializer, Object device) throws ReflectiveOperationException {
        List<?> devices = (List<?>) Spatializer.class.getMethod("getCompatibleAudioDevices").invoke(spatializer);
        return devices.contains(device);
    }

    void setEnabled(Spatializer spatializer, Object device, boolean enabled) throws ReflectiveOperationException {
        String method = enabled ? "addCompatibleAudioDevice" : "removeCompatibleAudioDevice";
        Spatializer.class.getMethod(method, attributesClass).invoke(spatializer, device);
    }

    static boolean isBoundMediaOutput(AudioManager audio, String address) {
        List<AudioDeviceInfo> outputs = audio.getAudioDevicesForAttributes(MEDIA);
        if (outputs.size() != 1) return false;
        AudioDeviceInfo device = outputs.get(0);
        return device.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
            address.equalsIgnoreCase(device.getAddress());
    }

    /** Returns true when the audio policy can route a SPATIALIZER output to this A2DP device. */
    static boolean canBeSpatialized(String address) {
        if (address == null || address.isEmpty()) return false;
        try {
            Class<?> audioSystem = Class.forName("android.media.AudioSystem");
            Class<?> attrsClass = Class.forName("android.media.AudioDeviceAttributes");
            Object device = attrsClass.getConstructor(int.class, int.class, String.class)
                .newInstance(ROLE_OUTPUT, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, address);
            Object devices = Array.newInstance(attrsClass, 1);
            Array.set(devices, 0, device);
            AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(48000)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
                .build();
            Method canBe = audioSystem.getMethod(
                "canBeSpatialized", AudioAttributes.class, AudioFormat.class, devices.getClass());
            return Boolean.TRUE.equals(canBe.invoke(null, MEDIA, format, devices));
        } catch (ReflectiveOperationException | RuntimeException error) {
            return false;
        }
    }
}
